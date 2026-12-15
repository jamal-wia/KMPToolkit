# kmptoolkit-storage — Platform notes

What is actually on disk, why the crypto looks the way it does, and the two platform traps that
shaped this module's implementation.

## Minimums

Android API 24, iOS 15 (what Kotlin/Native links for every iOS target by default), and JDK 21 on desktop. The desktop OS-key store additionally needs a
native binding: JDK 22 or newer (built in) or JDK 21 with `kmptoolkit-storage-jna`; a libsecret of 0.19 or newer on Linux.

## Permissions and app configuration

**None.** No Android permission is declared or required, nothing goes into `Info.plist`, and no
entitlement is needed for the default configuration.

The one exception is opt-in and yours: passing `accessGroup` in `IosSecureStorageOptions` to the iOS
`createSecureKeyValueStorage` requires a matching **Keychain Sharing** entitlement in your app. The
library cannot check that for you — a group you do not have makes every operation fail with
`StorageError.Unsupported(UnsupportedReason.MISSING_ENTITLEMENT)` (the Keychain status `-34018`).

Following the repository rule in `docs/01-architecture.md`, this module declares nothing in its own
`AndroidManifest.xml`. There is, in fact, no manifest to declare it in.

## Where your data actually lives

Every identifier is derived from `StorageConfig.name`, which defaults to your application id. Given
a name `N`:

| | Android | iOS | Desktop (`jvm`) |
|---|---|---|---|
| Plain store | `SharedPreferences` file `N.kmptoolkit.storage` | `NSUserDefaults` suite `N.kmptoolkit.storage` | file `N.kmptoolkit.storage.properties` in the directory you pass |
| Secure store | `SharedPreferences` file `N.kmptoolkit.securestorage` | Keychain `kSecAttrService` = `N.kmptoolkit.securestorage` | file `N.kmptoolkit.securestorage.bin` (OS-key store) or `N.kmptoolkit.appkeystorage.bin` (app-key store) in the directory you pass, see "Desktop secure stores" |
| Encryption key | AndroidKeyStore alias `N.kmptoolkit.securestorage.key` | held by `securityd`; no alias of ours | the OS key store (macOS keychain item, Windows DPAPI blob in the file, Linux Secret Service item), or the key your app provides |

On desktop `N` has no default — there is no application id to derive it from — so
`StorageConfig.name` is required there.

These strings are an implementation detail — they are documented so you can find your own data with
`adb shell` or a Keychain dump, not so you can depend on them. They are also the reason
`StorageConfig` exists at all: nothing here is a constant baked into the library, so two apps, or
two KMPToolkit-based libraries in one process, cannot collide.

The suffix on the plain store is load-bearing on iOS. `NSUserDefaults(suiteName:)` returns the
**standard** defaults when the suite name equals the app's bundle identifier, and this module's
`clear()` is `removePersistentDomainForName` — on the standard domain that would wipe everything the
app and every embedded SDK ever wrote. Because the suffix is always appended, the resolved suite name
can never equal the bundle id, even if you pass it explicitly as `name`.

`NSUserDefaults` treats one key name specially: a string stored under `AppleLanguages` (the preferred languages, an array
the system owns) never reads back, so the plain iOS store refuses `put` for that key with
`StorageError.OperationFailed(PUT)` instead of answering `Success` and then `null`. Android and the JVM accept the name.

## Android: why not Tink, and why not `EncryptedSharedPreferences`

The code this module was ported from used **Tink** (`com.google.crypto.tink:tink-android`) with an
`AndroidKeysetManager`: a keyset stored in its own preferences file, wrapped by an Android Keystore
master key, encrypting values with AES-256-GCM. This module instead calls the Android Keystore
directly — `KeyGenParameterSpec` for an AES-256 key, `Cipher("AES/GCM/NoPadding")` for the values,
`Base64(version ‖ iv ‖ ciphertext ‖ tag)` on disk.

The three candidates and what decided it:

| Option | Cost to a consumer | Status | Verdict |
|---|---|---|---|
| `tink-android` | roughly **1 MB** of APK, plus a protobuf runtime, in every consumer whether or not they use the secure store | healthy, actively maintained | rejected on size |
| `androidx.security:security-crypto` | similar — it depends on Tink itself | `MasterKey` / `EncryptedSharedPreferences` **deprecated upstream since 1.1.0-alpha06, with no replacement shipped** | rejected on both |
| AndroidKeyStore + `Cipher` | **zero** added dependencies | platform API, available since API 23; this module's `minSdk` is 24 | **chosen** |

The reasoning, stated plainly because a consumer deserves to know why their APK would have grown:

- **A megabyte is a lot to pay for an abstraction over an API we then call anyway.** Tink's value is
  its key management — key rotation, keysets with multiple versions, an envelope format that
  survives an algorithm migration. This module stores a handful of short-lived tokens under a single
  key, and none of that machinery is exercised. Tink would have added weight to every consumer,
  including the majority who use only the plain store, in exchange for capability nobody here uses.
- **The deprecated option is not an option.** `androidx.security-crypto`'s replacement was never
  shipped; building a library's security story on an API its own maintainers have abandoned is a
  migration scheduled for an inconvenient date.
- **The direct implementation is small enough to read.** It is one key, one transformation, one
  framing: the cipher itself is about a hundred lines (`ValueCipher.kt`, with its key source and errors, a few
  hundred) — small enough that a consumer auditing what happens to their
  tokens can finish in a sitting, which is not true of Tink.

What this trade costs, honestly:

- **No key rotation.** The envelope carries a version byte, so the format can evolve, but nothing
  rotates the key. Changing the algorithm without a migration means every existing entry reads back
  as `Undecryptable`. Acceptable because that is already a reachable state (see below) and every
  consumer must handle it; not acceptable for data a user cannot re-acquire, which this store is
  not for.
- **No FIPS story, no key-hierarchy features.** If you need those, you need Tink, and you should
  build on it directly rather than through this module.
- **We own the framing.** IV length, tag length and Base64 flags are ours to get right, and are
  pinned by tests in `KeystoreValueCipherTest` for exactly that reason.

Two further choices inside that implementation:

- **`setUserAuthenticationRequired` is off by default.** An auth-bound key would make every read fail
  outside a recent unlock, which breaks a cold start and a background sync. Opt in with
  `AndroidUserAuthentication` (see "User authentication" below, with the cost described there); the
  library never shows the prompt, your own `BiometricPrompt` flow opens the window.
- **Hardware backing is neither required nor checked.** On a device with a TEE or StrongBox the
  platform uses it; on one without, the same API gives a software-isolated key. Refusing to store a
  token on the weaker device would only push you into storing it somewhere worse.

### The Android failure you must handle

**The envelope.** Every secure value is `Base64(version ‖ iv ‖ ciphertext ‖ tag)`: a version byte (currently `1`), the
12-byte IV, and the AES-GCM ciphertext with its 16-byte tag. The version byte and the key name the value is stored
under are authenticated associated data, so a ciphertext copied from one key to another in the preferences file (for
example the access token over the password), or one whose version byte was changed, fails its tag and reads as
`Undecryptable`. The version byte lets the format evolve and makes a downgrade detectable.

**Entries written before the version byte** (4.0.0 and 5.0.0: `Base64(iv ‖ ciphertext ‖ tag)`, the 5.0.0 ones bound to
their key name, the 4.0.0 ones bound to nothing) are read while the store has not been migrated. The first call that
can reach the Keystore key (a `get` of an existing entry, or a `put`) runs a one-time pass that re-encrypts every
readable old entry into the versioned format and then records, in the same preferences file under a reserved name
(`.kmptoolkit.envelope-format`; a key of that exact name is refused with `InvalidValue`), that the store is migrated.
The pass writes each entry with compare-and-set: an entry that was written or removed meanwhile, such as a background
token refresh, is never overwritten with the old value or brought back. A pass that cannot finish (the Keystore is
unavailable, a fault that may pass) changes nothing it did not rewrite and is retried by the next call. **After the
pass an entry without the version byte is `Undecryptable(key)`**: the old fallback that accepted unbound entries for
ever is closed. `clear()` keeps the record; a fresh store is recorded by its first write. An entry too short to hold
its IV and tag (a truncated or hand-edited value) is skipped as malformed: it stays `Undecryptable(key)` and never
keeps the pass from finishing. Length is checked before any decryption, because the AndroidKeyStore answers a too-short
input with an exception other than a bad tag. The pass runs under a per-file migration lock taken with `tryLock` (an
operation that finds a pass running does not wait for it), not under the alias lock: the alias lock only orders key
resolution, the pass is a per-file read-modify-write.

**Downgrading** the library after upgrading to this format loses the secure values: an older version cannot read a
versioned entry and reports it `Undecryptable`.

The Keystore key can be lost: an app restored to a new device from a backup carries the ciphertext without the key,
and the platform can invalidate a key permanently (`KeyPermanentlyInvalidatedException`). Reads of the affected values
return `StorageError.Undecryptable`. The module recovers as far as it can, so a store is never bricked for the life of
the install: a key the platform reports as permanently invalidated (at the lookup, the provider's
`UnrecoverableKeyException("User changed or deleted their auth credentials")` with no cause; when the key is first used, a
`KeyPermanentlyInvalidatedException`) is deleted and replaced by a new one under the alias lock (compare-and-delete: only the
dead key itself, never a newer one another caller made). *New* writes succeed again, old values are
`Undecryptable(key)`, and nothing can recover them.

A decrypt that fails for a *transient* keystore reason is the exception: when anything in the
failure's cause chain is an `android.security.KeyStoreException` whose `isTransientFailure()` is
`true` (a keystore daemon restarting, a provider briefly busy), the read returns
`StorageError.Unavailable` — retry later, nothing is lost — instead of `Undecryptable`. The cause
chain is walked because the platform usually delivers that exception wrapped in an
`InvalidKeyException` or a `ProviderException`. **This is API 33+ only**: `isTransientFailure()` does
not exist below it, so on API 24–32 every decrypt failure other than an unreachable key store is
still `Undecryptable`, as before. A failure the platform does not call transient is never remapped.

The same rule protects the key itself: a transient fault never makes the module drop its cached key
and look the alias up again, and a transient `UnrecoverableKeyException` during that lookup never
deletes the alias. An alias is deleted only on proof, and an `UnrecoverableKeyException` alone is not proof (a keystore
fault and a locked device look the same on API 24-32). The proof is the platform's own verdict in the form it has at a
lookup: the provider's lookup (`KeyStore.getKey`, `engineGetKey`; API 30, 31, 34 and 36.1, read from the framework
bytecode) turns the daemon's `KeyPermanentlyInvalidatedException` into an `UnrecoverableKeyException` with **no cause** and
exactly the message `User changed or deleted their auth credentials`; that form, or a `KeyPermanentlyInvalidatedException` in the cause chain,
deletes the alias. Every other lookup failure, notably `UnrecoverableKeyException("Failed to obtain information about key")`
with the daemon's `KeyStoreException` as its cause, a locked device and every unknown failure, deletes nothing and answers
`Unavailable`. Such a store stays `Unavailable` until the lookup succeeds (the cipher never gets a key handle to repair
it), and a key that stays unreachable can be recovered only by clearing the app data: the deliberate price of never
destroying values over a fault that passes. API 28 never reports the invalidation at the lookup, only when the key is
first used, where the cipher's own handling replaces it.

The key is looked up with `KeyStore.getKey`, never `KeyStore.getEntry`. On API 31+ (keystore 2) `getEntry` does not reach
`engineGetKey`: the provider does not override `engineGetEntry`, and the libcore default asks `engineIsKeyEntry` and
`engineContainsAlias` first, which swallow every failure of the keystore daemon and answer "no such alias". With
`getEntry` a busy or restarting daemon at the lookup would look like an empty alias, a new key would be generated over
the live one, and every stored value would be lost. `getKey` answers `null` only for "key not found" and reports every
other failure as an exception, so the rules above (delete only on proof, otherwise `Unavailable`) apply to a real device.
(Found by reading the framework bytecode of API 31, 34 and 36.1, not observed on a device.)

An alias that holds a key which is **not a secret key** (for example an asymmetric key another component filed under the
library's alias, `<name>.kmptoolkit.securestorage.key`) is not taken for an empty alias: it is an
`UnrecoverableKeyException` that is no proof, so nothing is generated over it, nothing is deleted, and the store answers
`Unavailable`.

**A loss no code can prevent.** On API 24-30 (keystore 1) the provider's `engineGetKey` itself starts with
`KeyStore.contains()`, which turns a lost connection to the keystore daemon into `false`. If the daemon dies at exactly
that moment the alias looks empty with `getKey` as with `getEntry`, and the store generates a new key over the existing
one: the stored values become `Undecryptable`. The window is the length of one call and needs the daemon to die inside
it; the library cannot close it, and the same holds for the two-process case below. Not observed on a device.

The lookup-time deletion runs only on the first key resolution in a process. A key the platform rejects later is forgotten and looked up again once, but
that lookup never deletes: if it hits an unrecoverable entry — which on API 24-32 a keystore fault
also looks like, since nothing there can name a transient failure — the call fails with
`StorageError.Unavailable` and the next process start recovers a key that was proven dead. A read that
hits a transient fault reports `Unavailable`; a write reports `OperationFailed`. The key and the
stored values are kept either way, so a momentary outage costs a retry, never the stored values.

### The key is created once per process, never once per caller

The key is generated on first use, and "look the alias up, generate if it is missing" is two
Keystore calls. Generating under an alias that already exists does not fail — it replaces the entry.
Before 3.0.0 nothing ordered those two calls, so two first uses that overlapped — two coroutines on
a fresh install, or two stores over the same configuration — could each generate a key; the later
one won the alias, and every value encrypted under the earlier one became `Undecryptable`. The same
gap existed in the recovery from a permanently invalidated key, where a late caller could delete the
replacement key another caller had just made.

The lookup now runs under one lock **per alias** for the whole process, shared by every store
instance over that alias, and asks the Keystore again once it holds the lock — so the second caller
finds the first caller's key. A slow Keystore call for one alias never stalls the stores of another
alias, and a key that is already resolved is answered from a process-wide per-alias cache without
taking any lock. The lock is held only while a key is resolved, dropped or deleted.

**One process per store.** An in-process lock cannot order two *processes*, and the AndroidKeyStore
has no atomic create-if-absent. If your app runs components in a second process
(`android:process`), do not give that process the same secure store, or make sure the main process
has written to it at least once before the other one can start.

### Key options: StrongBox and an unlocked device

`createSecureKeyValueStorage(context, config, options)` takes an `AndroidSecureStorageOptions` (a plain class, not a
data class) with three properties (the third, `userAuthentication`, has its own section below). They apply **when a key is generated**; a key that already exists keeps the
properties it was generated with, and the library has no call that regenerates it (that would make every stored value
`Undecryptable`). To get a key with new properties, open the store under another `StorageConfig.name` and move the
values you want to keep, or clear the app's data.

- `keyBacking`: `DEFAULT` (the platform default, TEE or software; never fails for lack of hardware),
  `PREFER_STRONGBOX` (a StrongBox when the device has one, otherwise the default key; read what you got with
  `storage.androidKeySecurityLevel()`), `REQUIRE_STRONGBOX` (a StrongBox or nothing *when the key is generated*: on a device without one, and on
  every device below API 28, the first use answers `Unsupported(HARDWARE_UNAVAILABLE)`, no key is generated and nothing
  is cached, so a later call tries again. An alias that already holds a key keeps it, StrongBox or not, and answers
  no `Unsupported`: that happens when an app switches from `DEFAULT`, or when another store with the same
  `StorageConfig.name` was opened with other options earlier in the process. Check `androidKeySecurityLevel()`).
- `unlockedDeviceRequired` (`setUnlockedDeviceRequired`, API 28 and newer, ignored below): the key works only while the
  device is unlocked. While it is locked, calls that need the key answer `Unavailable`; the key is kept, is never
  looked up again, and the same call succeeds after the user unlocks. Do not enable it for a store that a background sync
  must read while the device is locked. The platform reports a locked device in a different form per level, and the
  library recognises each one: API 28-30 as `UserNotAuthenticatedException`; API 31 and later (keystore 2, KeyMint
  `DEVICE_LOCKED`, -72) as a plain `InvalidKeyException("Keystore operation failed")` around an
  `android.security.KeyStoreException`, with no `UserNotAuthenticatedException` in the chain. From API 33 the library asks
  the platform (`KeyStoreException.requiresUserAuthentication()`). On **API 31 and 32** nothing public reads the code, and
  the library does not read the hidden method (a non-SDK interface a consumer's StrictMode or store review would flag),
  so it recognises the exact shape (an `InvalidKeyException` that is not one of the platform's named subclasses, that
  message, a `KeyStoreException` as its cause) and only for a store opened with `unlockedDeviceRequired`. The price there:
  another refusal of the same shape for such a store (a rate limit, a system error) also answers `Unavailable` and keeps
  the key, which is a "retry later" answer, never a lost-value one. A store without `unlockedDeviceRequired` takes
  nothing for a locked device on 31 and 32: if its alias holds a key that was generated with the option (an earlier version of the
  app, or another store of the same name), a read while the device is locked answers `Undecryptable(key)` there, so open every
  store of one name with the same options. The API 31+ form comes from the platform source and the framework bytecode
  and is not observed on a device.

### User authentication

`AndroidSecureStorageOptions(userAuthentication = AndroidUserAuthentication(validitySeconds = 30))` binds the key to the
user: after the user has authenticated, the key can be used for `validitySeconds`; outside that window every call that needs
the key answers `AccessDenied` (retry only after the user has authenticated, never in a loop, never delete anything in
reaction to it). It is a plain-class option like the other two and applies **when the key is generated**: an existing key
keeps the properties it has.

- **The library never shows a prompt.** It has no UI and no `Activity`. The app authenticates the user with its own
  `BiometricPrompt` (or the confirm-credential screen); the platform then opens the window for the key. `ensureKey()` is the
  probe: `Success` inside the window, `AccessDenied` outside it.
- **Which calls need it.** Those that use the key: `put`, `get` of an existing entry, `ensureKey()`. Reading an absent key,
  `remove`, `clear()` and `androidKeySecurityLevel()` use no key operation and answer without authentication. A migration
  pass (see above) that meets a closed window stops without recording the migration and finishes in a later call.
- **`allowDeviceCredential`** (default `true`): a strong biometric or the device credential (PIN, pattern, password)
  authenticates. `false` accepts a strong biometric only, which needs API 30 (`setUserAuthenticationParameters`); below it
  the platform cannot tell the two apart for a time-bound key, so the store refuses to generate the key and answers
  `Unsupported(HARDWARE_UNAVAILABLE)` rather than silently accepting the credential too. Below API 30 the window is
  `setUserAuthenticationValidityDurationSeconds`.
- **`validitySeconds`** is at least 1 (`IllegalArgumentException` otherwise). Per-use authentication (a `BiometricPrompt`
  crypto object for every operation) is not offered: it cannot work without a UI of the library's.
- **A secure lock screen is required** to generate a key bound to authentication. Without one the call answers
  `Unavailable` and nothing is generated or cached; the same call succeeds once the user has set one.
- **Invalidation.** The platform invalidates such a key for good when the lock screen is removed
  (`KeyPermanentlyInvalidatedException`). A change of the enrolled biometrics invalidates it only for a biometric-only key
  (`allowDeviceCredential = false`, with the platform default `setInvalidatedByBiometricEnrollment(true)`): the default
  key, which also accepts the device credential, is bound to the device credential and survives an enrolment change
  (by reading the framework's `KeyStore2ParameterUtils.addSids`, API 34). A biometric-only key also needs an enrolled
  biometric to be generated: without one the platform refuses (`IllegalStateException`) and the store answers
  `Unavailable` until a biometric is enrolled, as it does without a lock screen. The store handles it as it handles any permanently invalidated
  key (see above): the dead key is deleted, a new one is generated with the same options, writes succeed again and the old
  values are `Undecryptable(key)`. Generating the new key needs a lock screen (`Unavailable` until there is one).
- **With `unlockedDeviceRequired` as well**, the library cannot tell a locked device from an unauthenticated user (on every
  level both are recognised as one state, see "Key options"), so such a store answers `AccessDenied` for either. Without `userAuthentication` that refusal is a locked device and
  answers `Unavailable`.

Not observed on a device: the validity window, the invalidation by a lock-screen removal or an enrolment change, the
missing-lock-screen and missing-biometric failures, the exact exception `KeyStore.getKey` throws for an invalidated key (also on API 31+, where it may instead answer `null` if the keystore already deleted the key when the lock screen was removed) and the prompt flow need a real Keystore and a lock screen. The host tests cover the key parameters per API level, the
mapping, the lifecycle (cancellation, a dismissed prompt, a seeded storm over a window that opens and closes) and the
replacement of an invalidated key through a fake Keystore whose key handle refuses as the platform does.

`androidKeySecurityLevel()` resolves the key if needed and returns `SOFTWARE`, `TRUSTED_ENVIRONMENT`, `STRONGBOX` or
`UNKNOWN`. From API 31 the platform names the level; below it only "inside secure hardware" is known, which cannot tell a
trusted environment from a StrongBox, so a hardware key there is `UNKNOWN` and a software key `SOFTWARE`. A store this
factory did not create (a test double, a decorator) answers `Success(UNKNOWN)`.

`ensureKey()` resolves the key through the same path a `get` takes, creating it on a first run, runs one cipher
initialisation, and writes no entry. It answers what the other calls answer, with no effect on stored values:

| Situation | Result |
|---|---|
| `REQUIRE_STRONGBOX` on a device without a StrongBox | `Unsupported(HARDWARE_UNAVAILABLE)` |
| `PREFER_STRONGBOX` without a StrongBox | key generated with the default backing; `androidKeySecurityLevel()` reports it |
| `unlockedDeviceRequired` while the device is locked (every level, see "Key options") | `Unavailable` |
| `userAuthentication` outside the validity window (`UserNotAuthenticatedException`) | `AccessDenied(cause)`; the key is kept |
| `userAuthentication` on a device without a secure lock screen, or while the dead key cannot be replaced | `Unavailable` |
| `userAuthentication` with `allowDeviceCredential = false` below API 30 | `Unsupported(HARDWARE_UNAVAILABLE)` |
| the platform reports the key permanently invalidated | the dead key is deleted and a new one generated under the alias lock; old entries `Undecryptable(key)`; writes and `ensureKey()` succeed |
| a tag that fails on an entry | `Undecryptable(key)` |
| the Keystore will not open, or a fault the platform calls transient (API 33+) | `Unavailable` (a transient fault on a write is `OperationFailed`, as before) |
| any other failure of `ensureKey()` | `OperationFailed(ENSURE_KEY)` with no key |

Not observed on a device: a real StrongBox, the `Unsupported` answer on an emulator without one, and a locked
emulator (the exception chain of a locked device on API 31 and later is read from the platform source and bytecode). The StrongBox fallback and every mapping above are covered on the host through seams.

### Writes use `commit()`, not `apply()`

`apply()` returns before the write reaches disk, which would quietly break the durability half of
the contract — a token written immediately before the process is killed would be gone — and it has
no way to report failure, which would make `StorageError.OperationFailed` unreachable. The cost is a
blocking write of a few hundred bytes.

## iOS: the Keychain query must not be a bridged Kotlin `Map`

This is the trap that shaped `KeychainQuery.kt`, and it is worth stating precisely.

The obvious Kotlin/Native spelling of a `SecItem*` call builds an `NSMutableDictionary` (or a Kotlin
`Map`) and bridges it with `CFBridgingRetain(...) as CFDictionaryRef`. It is what most sample code
does, it is what the donor implementation this module was ported from did, and **on iOS 26 the
Security framework rejects it with `errSecParam` (`-50`)**.

What makes it expensive is the symptom rather than the cause: the rejection arrives as a status code
on a call nobody expects to fail, so an app that ignores the status sees a Keychain that is
mysteriously always empty, or — when the failure lands inside a startup path that waits on a token —
a hang on the splash screen with no error anywhere.

This module therefore builds every query with `CFDictionaryCreateMutable` and adds entries
individually with `CFDictionaryAddValue`:

<!-- listing -->
```kotlin
KeychainQuery()
    .apply {
        putConstant(kSecClass, kSecClassGenericPassword)
        putString(kSecAttrService, service)
        putString(kSecAttrAccount, key)
    }
    .use { SecItemCopyMatching(it, result.ptr) }
```

`kSec*` globals are already `CFTypeRef`s and are passed straight through; our own strings and data
are bridged with `CFBridgingRetain` and released by `KeychainQuery.use`, which balances every
retain and releases the dictionary. `IosSecureKeyValueStorageTest` pins the behavior by asserting
that a query built this way is **not** answered with `errSecParam`.

If you ever edit that file: do not "simplify" it back to a dictionary literal.

### Other iOS specifics

- **Items outlive an app uninstall.** iOS does not remove an app's Keychain items when the app is
  deleted, so a reinstall can read a token written by the previous install. If that is wrong for
  you, clear the secure store on first run, keyed off a flag in the plain store — which *is* removed
  with the app.
- **`put` updates before it adds.** `SecItemAdd` on an existing item fails with `errSecDuplicateItem`
  rather than replacing it, so an unconditional add would make `put` non-overwriting. Every write
  carries the configured accessibility, the update of an existing item included: a changed
  `IosSecureStorageOptions.accessibility` reaches each item on its next `put`, and an item that is never
  written again keeps the class it was stored with (`clear()` moves everything at once). Another writer or
  remover (a second coroutine, a second store over the same service, an app extension in the access group) can
  change the item between the update and the add, so a miss is retried: update, then add, up to eight rounds
  (`MAX_WRITE_ATTEMPTS`), each lost round meaning someone else made progress. A `put` therefore never fails
  because it raced another write or a `remove`; it gives up with `OperationFailed(PUT, key, -25299)` only after
  eight lost rounds in a row, and never reports a value that is not stored.
- **`clear` deletes by service, in one access group.** One `SecItemDelete` matching the store's
  `kSecAttrService`, no account, `kSecAttrSynchronizable = kSecAttrSynchronizableAny` (local and iCloud
  items alike) and exactly one `kSecAttrAccessGroup`: the one in `IosSecureStorageOptions.accessGroup`, or,
  when that is `null`, **the app's default access group**. A delete that names no group matches every group
  the app belongs to, so it would also remove a same-named store's items in a shared group; the library
  therefore resolves the default group first. It does so with a probe item (service
  `<store service>.accessgroupprobe`, account `kmptoolkit.accessgroupprobe.<random UUID>`, a new account on every
  call) that it adds without a group and reads the group of from the answer, then removes inside the same
  `clear()`. The unique account is what keeps the group honest: no lookup is made, so a probe that another
  process left in its own default group (an app extension killed mid-`clear()`) is never mistaken for this app's, and
  concurrent `clear()` calls cannot collide on the probe. The removal names the probe service and the resolved
  group but no account, so it also sweeps a leftover of this app's own default group; one in another group is left
  alone. If the group cannot be resolved (for example before the first unlock, when the probe cannot be added),
  `clear()` fails and deletes nothing; when the probe was added but the answer named no (or a blank) group, or the
  delete of the probe by group failed, the probe is deleted by its own unique account, with no group, before the
  failure is returned (the cleanup's status is ignored, the original failure is kept), so a failed `clear()`
  leaves no probe behind, unless the cleanup delete fails as well; that one probe is swept by the next successful
  `clear()`. Items
  written by another store, another framework, or the same app under a different service are not matched.
  (Changed in 6.0.0: earlier versions sent no group and no synchronizable attribute, so they could also
  remove a shared-group store's items and missed the store's own iCloud items.)
- **Known limit: with `accessGroup = null`, `get`, `put` and `remove` address every access group the app can
  reach.** Only `clear()` is pinned to the default group. A query that names no group matches items in every group
  of the app, so when a store with `accessGroup = null` and a same-named store in a shared group (another
  `accessGroup`, or an app extension) exist side by side, the first one's `get` can return the second one's value,
  its `remove` can delete it, and its `put` can overwrite it instead of adding to its own group. Reads and
  writes are not narrowed to the default group on purpose: items created under an earlier default group (the
  `keychain-access-groups` order changed between releases) would then become invisible, which is a data loss.
  When a store with `accessGroup = null` and a same-named store in another group can exist side by side, give the `null` store an explicit
  `accessGroup`, or give the stores distinct names. To keep reaching the items the `null` store already wrote, that group must be the app's default
  group (the first entry of its `keychain-access-groups`, or its application identifier when there is none): the Keychain filed those items there, and
  any other identifier makes them look missing.
- **Reads and writes name the exact `synchronizable` value**, so a store only ever sees its own kind of
  item. `synchronizable = true` needs a portable accessibility (`WHEN_UNLOCKED` or `AFTER_FIRST_UNLOCK`),
  because iOS does not sync a `THIS_DEVICE_ONLY` item; the options class rejects the combination, and the
  default accessibility is `THIS_DEVICE_ONLY`, so pass both. Synchronizable items live in iCloud Keychain
  and leave the device, and an accessibility without `THIS_DEVICE_ONLY` lets an encrypted backup carry
  an item too.
- **`ensureKey()` never changes anything and never prompts.** It is an attribute-only
  `SecItemCopyMatching` for the store's service (no data requested), with `kSecUseAuthenticationUI` set to
  fail and `kSecAttrSynchronizable = Any`. No items is `Success`: there is no key to create. For a
  `userPresence` store that already holds items, whether the query answers `Success` or `errSecInteractionNotAllowed`
  (`Unavailable`) is **not observed on a device**: the `ensure-key-user-presence` case of the harness records it, and
  the mapping follows what it shows. Failures report `StorageOperation.ENSURE_KEY` with no key.
- **User presence (`IosSecureStorageOptions.userPresence`).** Items are stored with a `SecAccessControl`
  (`.userPresence`, `.biometryAny` or `.biometryCurrentSet`) instead of `kSecAttrAccessible`, protected by
  the configured accessibility class, and the sheet's reason is the app's `prompt`, passed through a fresh
  `LAContext` for each operation. iOS keeps one item per key, so the sheet shows on **every** `get`; an
  in-memory cache in the app is the answer, as for any prompting store. Replacing an existing item may show
  it too. Cancelling the coroutine that waits for the sheet dismisses it (the `LAContext` is invalidated).
  Changing `userPresence` for keys that already exist needs a `clear()`: an item cannot swap between
  an accessibility and an access control. **Not observed on a device:** the sheet, the exact status after
  a biometry re-enrollment, and whether an overwrite prompts are recorded by the `storage-ios-harness`
  module, which the owner runs; the notes here are updated with what it observes.
- **Statuses that are translated:**

  | Status | Result |
  |---|---|
  | `errSecItemNotFound` on `get` | `Success(null)` |
  | `errSecNotAvailable` (`-25291`), `errSecInteractionNotAllowed` (`-25308`) | `Unavailable` |
  | `errSecUserCanceled` (`-128`) | `AccessDenied(-128)` |
  | `errSecAuthFailed` (`-25293`) | `AccessDenied(-25293)` |
  | `errSecMissingEntitlement` (`-34018`), an access group the app is not in | `Unsupported(MISSING_ENTITLEMENT)` |
  | `errSecDecode` (`-26275`) | `Undecryptable(key)`; `Undecryptable(null)` for `ensureKey` and `clear` |
  | an unpaired surrogate in a key or value | `InvalidValue(key)`, before any Keychain call |
  | anything else | `OperationFailed(operation, key, platformCode)` |

  A `WHEN_PASSCODE_SET_THIS_DEVICE_ONLY` item is deleted by iOS when the passcode is removed, so a later
  read answers `Success(null)`, exactly as for a key that was never written.
- **The Keychain itself is not exercised by the unit tests.** A Kotlin/Native test binary has no usable
  Keychain; the store's logic runs against an in-memory model of the rules above, and everything only a
  device decides (default group resolution, synchronizable and group behaviour, accessibility on update,
  `-34018`, user presence) is a case of the `storage-ios-harness` module.
- **The plain store's writes cannot fail.** `NSUserDefaults` reports no status, so those operations
  always return `Success`. That is not a shortcut — there is genuinely no error to surface, and the
  result type exists for the Keychain store's sake. (The secure store's writes can fail: see the table.)

## Desktop

The `jvm` target exists because `KeyValueStorage` is a type shared code takes as a parameter, and an
app sharing that code with desktop could not compile it for desktop without the interface — see
[`../01-architecture.md`](../01-architecture.md#desktop-targets).

- **Where.** `createKeyValueStorage(directory, config)` writes one properties file,
  `<name>.kmptoolkit.storage.properties`, into the directory you choose. The library does not pick a
  directory for you: where an app keeps its files on desktop is the app's decision and differs per
  operating system. The directory is created on the first write.
- **Why a file and not `java.util.prefs`.** `Preferences` caps a value at 8 KB and a key at 80
  characters, which would break this module's contract that a long value round-trips, and it lives in
  the Windows registry on one OS and a plist on another. A properties file behaves the same
  everywhere.
- **Durability.** Every write rewrites the whole file into a temporary sibling, syncs it to the device
  and atomically renames it over the old one, so a process killed — or a machine losing power —
  mid-write leaves the previous contents. A temporary file a killed write left behind is removed by
  `clear()`, which matches only this store's own temporary names (`<file name><digits>.tmp`, the shape of
  4.x too, or, for a store file name longer than 232 UTF-8 bytes, the name cut to 215 bytes plus `~` and 16
  hex characters of its SHA-256 as the prefix), never a neighbouring store's in-flight file. Every read reads the file afresh. The write is
  [`kmptoolkit-files`](../kmptoolkit-files/01-overview.md)' `writeAtomically` (`Durability.Synced`): on
  Windows a replace blocked by another process that holds the file open is retried for up to about
  2 s, and when the file system refuses an atomic rename the write fails with `OperationFailed`
  instead of replacing the file non-atomically (earlier versions fell back to a plain replace).
- **Failures.** A corrupted or hand-edited file (a malformed `\uXXXX` escape), a name the file system
  rejects (`:` or `*` on Windows) and a denied security check arrive as `OperationFailed`, never as an
  exception. On Windows, a store whose name makes a reserved device name (`CON`, `NUL`, `COM1`, `aux`...:
  the part of the file name before its first dot) can be read but not written (`OperationFailed`); pick another
  name. A name that is a valid file name but longer than 232 bytes in all is still written: its temporary file
  uses a shortened, hashed prefix.
  The store is meant for a handful of small values; it is not a database.
- **Permissions.** The store file, its temporary siblings and the lock file are readable and writable by their owner only,
  from the moment they exist: POSIX mode 0600, or on Windows an ACL that grants only the current user and SYSTEM. A directory
  the store creates is 0700 (Windows: the same ACL, inheritable); a directory that already exists is never changed, so
  keep the directory you choose owner-only too (anyone who can write it can roll the file back or delete it). A volume that
  stores no permissions (FAT, exFAT) ignores the request, and the write still succeeds. An external `chmod` of the data file
  is undone by the next write, which replaces the file. **This is a behaviour change:** an app that shared the file with another
  OS user stops working. **macOS guarantees the mode, not the absence of an inherited ACL entry:** an extended ACL entry that the parent directory marks
  inheritable (`chmod +a "everyone allow read,write,list,add_file,file_inherit,directory_inherit" <dir>`, which any owner can set) is added to every new
  file and directory whatever mode is requested, and the JDK cannot clear it (check with `ls -le`, clear with `chmod -N`). The encrypted stores write only
  ciphertext and keep their key elsewhere, so owner-only is defence in depth there; for the plain store keep the directory under a parent without inheritable
  ACL entries.
- **Concurrency.** Instances over the same file in one process share a lock (a `KeyedMutex` keyed by the
  case- and Unicode-folded canonical path). Writes are also coordinated **across processes**: after the in-process
  lock, a `put`, `remove` or `clear()` takes `FileChannel.tryLock` on a separate sibling,
  `<file name>.lock`, so two app instances or two parallel tools never lose each other's updates. One budget of 10
  seconds covers both waits of a write, the in-process one and the file lock (polled every 25 ms): a write that cannot get
  both within it answers `StorageError.Unavailable` and changes nothing, however many writes queue in front of it, and the
  file is never touched without the lock. Only the waiting is timed, never the write itself. A lock dies with its process,
  so a killed holder never wedges the store.
  - The lock file is empty, is created the first time a write needs it (a read never creates it, and neither does a
    `clear()` of a store whose directory does not exist) through an atomic create-if-absent, owner-only from the moment
    it exists (POSIX 0600; the Windows owner-and-SYSTEM ACL), and is never renamed and never deleted by the library.
    On a volume without hard links (FAT, exFAT, or a mount that refuses links) it is created with `CREATE_NEW` and the
    same owner-only attributes (mode 0600 where the provider has POSIX modes; on Windows the owner-and-SYSTEM ACL); a file
    another creator made first is accepted, and if the ACL cannot be built the write answers `OperationFailed` and no lock
    file is created. Delete it by hand only while no
    process uses the store. When `<file name>.lock` would exceed 255 bytes, the file name is cut at a character
    boundary and `~`, 16 hex characters of its SHA-256 and `.lock` follow.
  - The lock is on the sibling and never on the data file because on Windows a mandatory lock on the data file would block
    the atomic rename.
  - Inside one JVM only one thread at a time ever opens a lock file: a process-wide claim per lock file (its folded canonical
    path) is taken first, and a contender of the same JVM is simply busy without opening anything. This is not
    cosmetic: POSIX file locks belong to the process, so closing any other channel of the lock file in the same JVM would
    silently release a lock a thread holds, and the JDK's own table of overlapping locks can lose an entry under that churn.
    Two names for one lock file that the folded canonical path does not join (a hard link) are outside the claim. The claim
    is per class loader, so for a **second copy of the library in one JVM** (a plug-in host, an application server) a
    contender that meets the JDK's JVM-wide overlapping-lock check keeps its lock-file channel open instead of closing it
    (one descriptor per such lock file for the life of the process, and only in that setup). That setup is **best effort
    against other processes**, not a guarantee: POSIX drops a process's lock when any descriptor of the file is closed, and
    the lock can be lost in three ways that no per-class-loader state can close. (1) A contender that found the lock held by
    another process closes its channel, and if the other copy takes the lock in the nanoseconds before that close, the close
    drops it. (2) At the hand-over between the copies, the holder releases its lock and only then closes its channel; a
    parked channel of the other copy polls every 25 ms, and if it locks between those two calls the holder's close drops
    its lock. (3) When a copy is unloaded, its parked channel is closed by the JDK's cleaner at the next garbage collection,
    which drops a lock the other copy holds at that moment. In each case two processes can hold the lock at once and an
    update can be lost. **Load the library once per JVM, in a shared parent class loader, wherever several processes
    write one store.** With one copy of the library none of this applies.
  - A lock file the process cannot create or open (a read-only directory, a lock path that is a directory, a lock path that is a
    symbolic link whose target does not exist) fails the write with `OperationFailed` at once, not after the wait limit. So does
    a lock path that is not a regular file (a named pipe, a device, a socket, or a link to one): the library never opens it,
    because opening a named pipe blocks until another program opens its other end, and no time limit or cancellation can end
    that. The same rule covers the properties file of the plain store: a path that is a named pipe fails every operation except
    `clear()` with `OperationFailed` and the pipe is never replaced; `clear()` removes it (the way out the class documents for a file
    that cannot be used, as for one that cannot be parsed), after which the store works again. An interrupted thread takes the lock
    normally (`FileChannel.tryLock` is not interruptible on any JDK checked, 17 to 25); the JDK then refuses that thread's file I/O,
    so its write answers `OperationFailed` (cause: an `IOException` that wraps `ClosedByInterruptException`) and writes nothing. The plain store never writes
    unlocked because of an interrupt: a file system without locks is told apart by the `IOException` of `tryLock` itself, never by
    an interrupt. Reads are unaffected by a lock path.
  - **A file system that refuses file locks** (the lock file opens but `FileChannel.tryLock` itself throws an
    `IOException`: NFS without a reachable lock daemon, some FUSE mounts) does not stop the plain store: such a write is
    coordinated within this process only, as before 6.0.0, and is still atomic, so a second process can lose an update there.
    The encrypted stores never degrade this way: they answer `OperationFailed` with the `IOException` as the cause and touch
    nothing. There is no signal to the caller for the plain store's degrade; keep a store on a local volume.
  - **Plain reads never wait.** A read takes no lock at all: every write publishes by atomic rename and `clear()` by one
    unlink, and a read opens the file once, so it sees a whole old or a whole new file, and a read racing a `clear()` sees the
    file or no file. On Windows a file that is open cannot be replaced, even when the reader opened it with share-delete
    semantics: a write retries its rename for about 2 s while another process holds the file. A reader of the same process would
    starve it (measured: 19 of 60 puts failed against four readers that reopen the store non-stop), so the reads and writes of one
    process also pass a fair in-process read-write gate on Windows: a write waits only for the reads that already started, the
    reads that come after it wait for the write, and a read gives up waiting after 250 ms and reads without the gate (a write
    held up by another process never holds this process's reads for its whole retry). No other host has the gate. Every write
    answers within the 10 s budget above.
  - Network file systems (NFS, SMB) may grant or refuse `tryLock` unreliably; keep a store on a local volume. Writes still
    never produce a torn file there, because every write is an atomic replace.
- **Native key-store calls (internal, for the desktop secure store).** The OS key stores are reached through one
  internal seam of 11 raw calls (macOS Security.framework: copy, add, delete, probe; Windows DPAPI: protect, unprotect;
  Linux libsecret: lookup, store, clear, default-collection-locked, backend-is-portal). It is `public` and
  `@ToolkitInternalApi` only because the optional `kmptoolkit-storage-jna` artifact implements it from another module;
  it can change in any release, and no FFM or JNA type appears in public API. There is deliberately no "update" call:
  a key item is deleted and created again, never updated.
  - **Binding selection** happens once per process, at the first secure call or probe, never when the plain store loads:
    `os.name` that is not macOS, Windows or Linux is `Unsupported(UNSUPPORTED_OS)`; a runtime of JDK 22 or newer uses the
    FFM binding (a JNA artifact on the classpath is ignored); JDK 21 uses the JNA binding if
    `io.github.jamal_wia.kmptoolkit.storage.jna.JnaNativeKeyStoreBinding` loads and is otherwise
    `Unsupported(UNSUPPORTED_RUNTIME)`. The class is found by that one fixed name; there is no `ServiceLoader`, no system
    property and no environment variable that selects or replaces a binding. A binding that cannot load (an
    `IllegalCallerException` under `--illegal-native-access=deny`, an `UnsatisfiedLinkError`, a `SecurityException`, any
    other `LinkageError`) is `Unsupported(NATIVE_ACCESS_UNAVAILABLE)`; so is a `LinkageError` thrown around a later call
    (for example a `NoSuchMethodError` on a JDK 22-24 runtime); the same holds for a `LinkageError` or any exception thrown by the
    binding's per-OS accessor itself (`macOs()`, `windows()`, `linux()`), in a secure store and in the probe. The decision,
    including a failure, is kept for the process.
  - **One native thread, time limits.** Native calls run on one dedicated daemon thread, started by the first call. A call
    that cannot show a dialog has a 10 s limit and then answers `Unavailable`; a hung OS call keeps the thread busy, so later
    calls time out instead of starting more threads. A call that had not started when its limit passed, or whose caller was
    cancelled, is withdrawn and never runs, so a timed-out write is never applied later. The withdrawal happens at the instant of
    the cancellation or of the limit, in the thread that cancels, not when the caller's own dispatcher gets round to resuming the
    caller: a busy dispatcher (a saturated `Dispatchers.IO`, a UI thread) cannot keep a cancelled caller's call queued for the native
    thread, which has just become free, to run. Every watch is registered before the call is queued (a call with a limit is queued inside the scope of its limit, after the
    watch on that scope), so neither a cancellation nor a limit is missed, and a limit that cannot be armed leaves the call
    unqueued. A
    caller that is already cancelled when it calls gets its `CancellationException` at once and queues nothing. A call that was
    already running cannot
    be stopped: its late result is discarded and the key bytes in it are wiped. A call that may show a dialog has no limit but
    stays cancellable. No store lock is held while a native call that can prompt is awaited. The native thread outlives what a
    call does to it: the interrupt status a call leaves behind is cleared after every call and does not end the loop, and a
    thread that cannot be created (a thread limit) answers that one call as failed and is created again by the next call. A native
    thread that dies with the executor still open (only an `Error` such as an `OutOfMemoryError` can end it) hands the calls
    queued behind it to a replacement thread, answers the call it was running as failed (unless even that fails: then the caller's own
    limit or cancellation ends the wait, and an interactive call waits until it is cancelled), and is replaced by the next call too; if
    no replacement can be made the queued calls answer as failed with that cause. A value a native call returned that does not
    reach its caller (the caller left first, or the delivery failed) is always handed to the wipe handler first, so a key is never
    left unwiped by a failed delivery. That holds for a caller whose dispatcher keeps the coroutines contract: a dispatcher whose `dispatch`
    throws loses the resumption of the awaiting coroutine inside kotlinx.coroutines, so that caller stays suspended and the value is neither
    delivered nor wiped (the executor cannot tell a dispatch that failed before it queued the resumption from one that queued it first,
    and wiping a value the caller may still read would hand it a zeroed key); the native thread survives and serves the next call. The same holds for what goes the other way: the copy of the data key that a call hands to the
    OS (the keychain add, the Secret Service store, the DPAPI protect) is wiped by the native thread when the call returns, and by the
    caller when the call can no longer start (withdrawn from the queue, executor closed), so a call that never ran leaves no live copy
    behind. After the executor is closed no thread is made.
  - **Known limit (Linux, between two processes; documented, not coded).** A `store` call that is already running when its 10 s limit passes
    cannot be stopped and may still land after another process's successful create of the key: the Secret Service replaces an item that
    has the same attributes (`secret_password_store`), so the winner's key is overwritten and the winner's file can no longer be read once
    the winner has to fetch its key again (after a restart). macOS is not affected (`SecItemAdd` refuses a duplicate item), and inside one
    process the single native thread runs the late write before the next create. It needs a stalled keyring for more than 10 s at the moment
    two processes race to create the first key of one store, and the D-Bus daemon's order of arrival normally decides it for the first
    request; no code at this level can force the order, so an application that runs several processes over one store should create its key
    once (`ensureKey`) before it starts them.
  - **The FFM binding (JDK 22 and newer, no third-party dependency).** It is compiled by a second compilation of the `jvm`
    target against the JDK 25 class library at bytecode 21, and packed into the same `jvm` jar; a plain-store app never loads
    it (nothing of `java.lang.foreign` is referenced outside the `internal/desktop/ffm` package, checked on the jar). Only the
    API of JDK 22 is used, and every build compiles the same sources a second time against the JDK 22 API, so a JDK 23+
    method fails the build instead of throwing `NoSuchMethodError` on a JDK 22-24 runtime. The JDK prints a native-access
    warning for it (JEP 454) unless the app passes `--enable-native-access=ALL-UNNAMED`; under `--illegal-native-access=deny`
    the binding fails to load and the answer is `Unsupported(NATIVE_ACCESS_UNAVAILABLE)`. The binding holds only the section
    of the running OS; libraries load by absolute path (`/System/Library/Frameworks/Security.framework/Security`,
    `%SystemRoot%\System32\crypt32.dll`) or, for libsecret, by the soname `libsecret-1.so.0` through the system loader.
    - **Every OS-allocated object is freed on every path.** Each raw call has a scope: the line after an object is created
      (`CFDictionary`, `CFString`, `CFData`, a `LocalFree` buffer, a `GError`, a `GHashTable`, a `GList`, a `SecretValue`) it
      is registered for release, and the scope releases in reverse order, wipes its native copy of the key, and only then
      frees its native memory. A failing allocation therefore frees what came before it. On macOS the `CFData` that wraps the
      key buffer is released first; the `CFData` that `SecItemCopyMatching` returns belongs to the Security framework (its retain
      count cannot show that nobody else owns its bytes), so it is copied out and released, not overwritten. On Windows the plaintext output of `CryptUnprotectData` is zeroed before
      `LocalFree`. libsecret wipes its `SecretValue` itself.
    - **macOS:** generic passwords of the login (file) keychain with `kSecUseDataProtectionKeychain = false` explicit;
      `kSecUseAuthenticationUISkip` is never used; with `allowUi = false` copy, add and delete carry
      `kSecUseAuthenticationUI = kSecUseAuthenticationUIFail`; the probe always suppresses UI. **Windows:** `GetLastError` is
      captured by the linker in the same call. **Linux:** lookup is `secret_password_searchv_sync` with
      `SECRET_SEARCH_ALL` (plus `SECRET_SEARCH_UNLOCK` when UI is allowed); a returned `SecretItem` that is locked is a
      locked match; `libsecret-1.so.0` that cannot be loaded, or one older than 0.19 (no `secret_password_search_sync`), answers
      the dedicated `SYMBOL_MISSING` status on every call and throws nothing. libsecret 0.19 is supported. The backend
      question ("did libsecret select its portal backend?") has no synchronous libsecret call: the binding runs the
      asynchronous `secret_backend_get` on a private thread-default `GMainContext`, iterates it on the native thread until the
      callback has fired (the way libsecret's own `_sync` functions work) and compares the backend's type name with
      `SecretFileBackend`, which libsecret also selects for Snap and for `SECRET_BACKEND=file`. libsecret 0.19 exports no
      `secret_backend_get` (0.20.1 and newer do), so there the answer is "no portal". The backend object libsecret returns is
      borrowed, never released (libsecret keeps the first one as its process-wide singleton). A default collection that does not
      exist counts as locked, because a store would have to create it, which prompts; the portal backend has none to lock.
    - **Running the real-store suites** (opt-in, never part of `jvmTest`): on a JDK 25 launcher through
      `./gradlew :kmptoolkit-storage:jvmTestFfm -Pkmptoolkit.secretstore=macos|windows|linux` (add
      `-Pkmptoolkit.secretstore.required=true` to turn a skip into a failure). The macOS suite creates only items whose service
      starts with `kmptoolkit-storage.test.ffm-` and deletes them; the Windows suite must run in the logged-on user's
      interactive session (a scheduled task with `/it`), because in a key-based ssh logon every DPAPI call answers 1312; the
      Linux suite needs a session bus and an unlocked default collection (`dbus-run-session` with `gnome-keyring-daemon
      --unlock`).

- **The optional JNA artifact `kmptoolkit-storage-jna` (internal, a bridge for JDK 21).** It implements the seam above with JNA, for
  applications that cannot run on JDK 22 or newer; on JDK 22+ the FFM binding inside `kmptoolkit-storage` serves and this artifact
  is ignored. It has no public API for apps: adding the dependency is the whole opt-in (the library finds
  `io.github.jamal_wia.kmptoolkit.storage.jna.JnaNativeKeyStoreBinding` by its fixed name). It is deprecated once the suite's
  desktop baseline reaches JDK 22.
  - **Dependency.** Only `net.java.dev.jna:jna-jpms` core, at the version `kmptoolkit-video-player-vlcj` already resolves
    (5.16.0, one catalog entry moved together with vlcj); never `jna-platform`. The jar carries about 30 prebuilt `libjnidispatch`
    binaries, extracted to a temporary directory on first use (set `jna.tmpdir` where the temporary directory is `noexec`, or the
    secure store answers `Unsupported(NATIVE_ACCESS_UNAVAILABLE)`). A notarised macOS app that adds this artifact must sign the
    nested `libjnidispatch.jnilib`. An app that also has plain `jna` (OSHI, Testcontainers) gets duplicate `com.sun.jna` classes:
    exclude one of the two artifacts. From JDK 24 the JDK prints a native-access warning for JNA (JEP 472) unless the app passes
    `--enable-native-access=ALL-UNNAMED`.
  - **Loading.** Constructing the binding and asking it for a platform's calls touch no library and make no operating-system
    call; JNA's native library and the system libraries load on the first call, on the native-executor thread. Plain-store apps
    never load any of it.
  - **Libraries, by absolute path or soname:** `/System/Library/Frameworks/Security.framework/Security` and CoreFoundation
    (macOS), `%SystemRoot%\System32\crypt32.dll` and `kernel32.dll` (Windows), `libsecret-1.so.0`, `libglib-2.0.so.0`,
    `libgobject-2.0.so.0` and `libgio-2.0.so.0` (Linux).
  - **Every raw call frees what the OS allocated and zeroes the native copies of the key that the binding itself allocates**
    (`CFRelease`, `LocalFree`, `g_error_free`, `g_free`, `g_list_free`, `g_object_unref`, `secret_value_unref`). Those copies are
    the add buffers (the mutable `CFData` and the block that fed it), the DPAPI buffers and the libsecret password buffer of a
    store. The `CFData` that a keychain read returns is not one of them: its bytes are read-only by Apple's contract, so the
    binding copies them into a Kotlin array (which the caller wipes) and releases the object without writing into it.
  - **libsecret older than 0.19** (a missing library, or any missing symbol the binding uses, `secret_password_search_sync` first)
    answers every Linux call with the dedicated `SYMBOL_MISSING` status, never an exception, so the secure store reports
    `Unsupported(NO_KEY_STORE)`. Only the load step catches an `UnsatisfiedLinkError` (for the required symbols, and for the two
    optional `secret_backend_get` symbols, whose absence means libsecret 0.19, which has no portal); a JNA that cannot load at
    all is a `LinkageError`, which is `NATIVE_ACCESS_UNAVAILABLE`.
  - **macOS.** `kSecUseDataProtectionKeychain = false` is set on every query; with `allowUi = false` the read, add and delete calls pass
    `kSecUseAuthenticationUI = kSecUseAuthenticationUIFail`, and on a macOS that has no such constant a non-interactive call
    answers `errSecNotAvailable` (-25291) without calling the keychain. The probe never prompts, whatever `allowUi` says.
  - **Linux.** An absent default collection counts as locked (using it needs the service to create one, which can show a
    prompt). The portal is recognised by asking libsecret which backend it selected: `secret_backend_get` (libsecret 0.20 or
    newer; there is no synchronous variant) runs on a private GLib main context pushed as the thread default, and the answer is
    the file backend (`SecretFileBackend`) that libsecret picks inside Flatpak. The binding never releases the `SecretBackend`
    it gets back, because libsecret caches it without a reference of its own. On the file backend the default collection is
    reported as unlocked without a D-Bus call. A libsecret older than 0.20 answers "not the portal". A `store` that libsecret
    answers FALSE without a `GError` is a failure (`G_IO_ERROR_FAILED`), never a success.
  - **ProGuard / R8.** The jar ships `META-INF/proguard/kmptoolkit-storage-jna.pro`, which keeps the binding class, the JNA
    interfaces and the native-callback interface of the package (bound by method name), `com.sun.jna.**`, and the class-file
    `Exceptions` attribute (`-keepattributes Exceptions`: JNA reads the `throws` clause to capture `GetLastError`, so a shrunk
    app would otherwise report every DPAPI failure as a generic one and never see "no user session"). R8 reads it from the jar;
    ProGuard does not, so copy it by hand (or into `configurationFiles` of the Compose Desktop plugin) for ProGuard and for any tool that
    ignores `META-INF/proguard`.
  - **Real-store suites** (opt-in, run on JDK 21 with this artifact): `-Pkmptoolkit.secretstore=macos|windows|linux`, with
    `-Pkmptoolkit.secretstore.required=true` to turn a skip into a failure; the Linux suite also takes
    `-Pkmptoolkit.secretstore.scenario=unlocked|nobus|noservice`.

- **Encrypted file format v1 (internal, for the desktop encrypted stores).** The encrypted desktop stores keep one binary
  file that is rewritten as a whole: magic `KTSS`, format version `1`, a kind byte (1 = an OS item holds the data key,
  2 = DPAPI-wrapped, 3 = passphrase, 4 = raw app key), a 2-byte header length and the header body, a 28-byte key-check
  (AES-256-GCM over an empty plaintext, authenticating every header byte before it), a 4-byte entry count, and the entries
  (name length, the name in UTF-8, a 12-byte nonce, a 4-byte length, the ciphertext with its 16-byte tag). **Entry names and
  the entry count are plaintext; only values are encrypted.** Every entry is authenticated together with the magic, the
  version, the kind and its own name, so an entry moved to another name, a downgraded version or a swapped kind fails its
  tag instead of reading as another value. Changing any header byte breaks the key-check (kinds 1 and 2) or the unwrapping of
  the data key (kinds 3 and 4, where it is indistinguishable from a wrong key). Whole-file rollback by someone who can write the
  file is possible and accepted; keep the directory owner-only.
  - Frozen by v1: the data key is 256 random bits from `SecureRandom`; every AES-GCM encryption (entry, key-check, key
    wrapping) uses a fresh 96-bit random nonce, never a counter or a derived value; a passphrase is Unicode NFC-normalised and then
    UTF-8 encoded before PBKDF2-HMAC-SHA256, so the same text typed composed or decomposed opens the same file; the
    iteration count accepted on open is 600,000 to 10,000,000 and the lower bound never rises within v1 (a raised default
    applies to newly written or re-keyed files only). A count outside the range is refused before any derivation, because
    `javax.crypto` PBKDF2 cannot be cancelled.
  - The parser checks every length against the bytes that remain before it allocates, rejects duplicate or non-UTF-8 entry
    names and trailing bytes, and never throws for any input. A file that fails to parse is not a store: it is reported as
    unreadable (`Undecryptable`), never as a wrong value.
### Desktop secure stores

Two encrypted stores exist on desktop, and both use the file format above. Neither is ever chosen for you.

| | `createSecureKeyValueStorage` | `createAppKeyEncryptedKeyValueStorage` |
|---|---|---|
| File | `<name>.kmptoolkit.securestorage.bin` | `<name>.kmptoolkit.appkeystorage.bin` |
| Lock file | the file name plus `.lock` | the file name plus `.lock` |
| Data key kept by | the OS key store (below) | wrapped by a key your app provides (passphrase or raw 256-bit key) |
| `protection` | `OS_KEY_STORE_USER_SCOPED`, known without I/O | `PASSPHRASE` or `APP_PROVIDED_KEY` |
| Native binding needed | yes (JDK 22+ built in, JDK 21 with `kmptoolkit-storage-jna`) | no, any OS and any JDK 21+ |

`StorageConfig.name` is required for both. A quarantined file is `<file>.undecryptable-<yyyyMMdd'T'HHmmss'Z'>` (UTC; `-1`, `-2`
after it when two quarantines land in one second); the library never deletes one. To start over after a forgotten passphrase
or a destroyed key, delete the store file (and, for an OS-key store, the key item).

#### The OS-key store

One 256-bit data key per store, kept in the running OS's key store; every value is AES-256-GCM under it. Nothing touches the
OS before the first call, and a problem is never answered with a weaker store.

| OS | Where the key is | Who else can read it | Prompts |
|---|---|---|---|
| macOS | a generic password in the **login (file) keychain**: service `<name>.kmptoolkit.securestorage`, account `dir-` plus 32 hex characters (the first 128 bits of SHA-256 over the canonical directory path as the volume spells it, never case-folded), label your `itemLabel` or the service | same-user code the user lets through the keychain's access prompt; every `java -jar` tool on one JDK shares one code identity | an access prompt when the code identity differs from the item's creator, the unlock prompt for a locked keychain |
| Windows | a DPAPI blob (current user, no UI) in the file header; entropy `kmptoolkit-storage:<service>`; there is no OS item, so nothing is ever orphaned | any process of the same user | never |
| Linux | a libsecret item with attributes `service` and `directory` (both are always passed, so only the own identity is touched), the key as base64, in the default collection (inside Flatpak with libsecret 0.20+ the portal backend, per app) | any same-user process while the collection is unlocked | the collection unlock, once per login session; KWallet may ask once |

The identity of a store is the **real path of its file as the volume spells it**: the canonical directory and the stored file
name (the service is that name without `.bin`), with no case folding (case folding is only for the in-process lock key, where
joining two names is harmless). Two directories that a volume keeps apart (`App` and `app` on Linux, `t_ı` and `t_i` on APFS)
are two stores with two keys, and two spellings of one name on a volume that folds case (macOS, Windows) are one file and
one identity: the stored spelling is used for the item, the header, the key cache, every read and every write, so a
`put` through the other spelling neither quarantines the file nor flips its name. The suffix is `.bin`
byte for byte, or `.bin` in another ASCII case (`.BIN`) when the store's own configured file name is not a link: on a volume that folds case the
configured `x.bin` and a stored `x.BIN` are one file (a case-only rename, or a file a user put there), and refusing its spelling would lock the
store's own file out for good; on a volume that tells the two apart the configured name can only resolve to `x.bin`. A store file that resolves
through a link you made to a name that does not end in exactly `.bin` has no identity, whatever the volume folds: every operation that needs one
answers `OperationFailed`, because the service is the name without its suffix and `X` and `X.bin` would otherwise share one key item (a create of
one would delete the other's key). Only ASCII case is folded; a look-alike (a dotless `i`, fullwidth letters, a combining mark) is never the suffix. On macOS the Unicode normalization form
(NFC or NFD) of the path and name is ignored (APFS and HFS+ ignore it too); elsewhere the stored form is kept. A file moved or
copied into another directory is a store whose key is lost (below), never one that opens another store's key. So is a
**case-only rename** of the store file's base name or of a directory on its path, on a volume that folds case (macOS, Windows): the stored
spelling is the identity, so the renamed file has another identity than the item the key was made for, `get` answers `Undecryptable(null)`,
and the next `put` moves the file aside (quarantine, never a deletion) and creates a new key; rename it back to get the data back (only the
`.bin` suffix is exempt from this, above). The identity
is derived again under the lock in every round and is never remembered: a file system that cannot be asked where the file
really is (an `IOException` or `SecurityException` while resolving the path) answers `OperationFailed` for that one call,
touches nothing and makes no OS call, and the next call asks again; there is no fallback path and so never a second identity
for the same store. **Known limits of the suffix rule (documented, not coded):** (1) NTFS compares names through its own upper-case table, which maps a dotless `ı` to `I`, so a
stored `x.bın` is the same file as the configured `x.bin` there, and that spelling is still refused as a name without identity (only ASCII case is
folded); a user would have to create or rename the file with a dotless `i` to meet it. (2) The question "is the configured name a link" is asked in the
round, a moment after the path was resolved: on a volume that does NOT fold case, a link of the user's own to the `.BIN` file of ANOTHER store that is
replaced by a regular file inside that window would be accepted with the other store's identity. Both need someone to act inside a window or against
the user's own files; (2) cannot happen on a volume that folds case.
**Residual:** on a Linux directory that is case-insensitive (ext4 casefold, vfat) the library lists the
directory to find the stored spelling, but a volume that hides it from the JDK would still give two spellings two identities.

**The data key is cached** in process memory per identity, shared by every instance over the same file. A cached key is never
trusted alone: every operation reads the file header under the lock and verifies its key-check with the cached key; a mismatch
drops (and wipes) the entry and fetches the key again. Under a provider that attaches a cause to its real tag failures (below) a mismatch on
a file WITH entries cannot be told from a provider failure, and a key that another process replaced (for example by `clear()` then `put`)
looks the same; the library therefore asks the OS item for its key only when the provider still seals and opens with the cached key (a pure
round trip, no native call), compares it, and replaces the cache only by a key that opens this very file. A provider that fails for
everything makes no fetch and keeps the cache; the failure is the answer. The costs: a transient token error on a warm store with entries costs
one fetch and the call succeeds; a file whose key-check no key opens (tampered) answers `OperationFailed` and costs one fetch per call, and with
`allowUserInteraction = true` that fetch can show a macOS access prompt; an item that is gone, or a macOS non-interactive not-found, while a key is
cached keeps the failure (the cached key may be the only copy of the real key). Nothing is ever written, quarantined or created for it, and a
file that keeps changing under the rounds can end in `Unavailable`, after at most four rounds and four fetches: the fourth round fetches the key
although no round is left to use it, so with `allowUserInteraction = true` such a file can cost one macOS access prompt that nothing uses (bounded,
and nothing is lost). One rare path fails a single call without asking the item again: a call that fetched the key in its first round, while
another call of the same process put a key into the cache in the meantime, meets a transient token error on that cached key in its second round;
the key it already holds is the one it compares, so it answers `OperationFailed` for that one call, never loses data, and the next call recovers
by the rule above.

**"The key is lost"** means exactly one of: a definitive not-found at the store's own identity (macOS -25300 from an interactive
call; Linux: no matching item in any collection, locked or not), a key-check that fails with the fetched key, a header whose
fingerprint or OS tag names another identity, or (Windows) DPAPI failing to unwrap while a one-byte round trip works. A locked,
dismissed, denied, hung or missing key store is **never** "lost": it answers `AccessDenied`, `Unavailable` or `Unsupported`, never
touches the file and never leads to quarantine or key creation. On macOS a -25300 from a call made with
`allowUserInteraction = false` is `Unavailable`, not "lost", **for a file with entries** (see "Not observed on a real keychain");
for a file with **zero entries** the same answer is read as "lost, zero entries", because nothing can be lost there (see the
crash state below).

What each call does (decided under the locks; every answer after the key has been verified first):

| Situation | `get` | `remove` | `put` | `clear()` | `ensureKey()` |
|---|---|---|---|---|---|
| no file | `Success(null)` | `Success` | create, then write | `Success`, nothing created | create |
| key fetched and verified | normal | normal | normal | empties the file, header kept | `Success` |
| key lost, entries present | an entry that exists: `Undecryptable(null)`; one that does not: `Success(null)` | drops that entry, copying the header and the other entries byte for byte | quarantines the file, creates a new key | empties the file, header kept | `Undecryptable(null)` |
| key lost, zero entries | `Success(null)` | `Success` | replaces the empty file with a new key | `Success` | replaces the empty file with a new key |
| one entry's tag fails | `Undecryptable(key)` for that key | drops it | overwrites it | as healthy | `Success` |
| OS locked, denied, hung, missing | the mapped error; the file is never touched | same | same | `Success` (no OS call) | same as `get` |
| file does not parse (bad magic, truncated, wrong kind, absurd lengths, ...) | `Undecryptable(null)` | `Undecryptable(null)`, untouched | quarantines it, creates a new key | quarantines it, creates nothing | `Undecryptable(null)` |
| file of a **newer** format version | `Undecryptable(null)` | `Undecryptable(null)` | `Undecryptable(null)`, untouched | quarantines it | `Undecryptable(null)` |

`clear()` never calls the OS: it works while the keychain is locked, which is what makes `clear()` (and, when only the key is lost,
`remove`) the way out of an `Undecryptable` store.

**Creating a key** happens inside both locks and in this order: the OS part that can fail without side effects first (Linux:
the session check, the collection-locked check when no dialog is allowed; Windows: the DPAPI call), then the empty sealed file
(`ExistingFile.Fail`, so another process that wins is detected and read), then the OS item (delete the item at the own
identity, then add: never an update), then the cache. A failure at any step undoes the previous ones, a quarantined file is
renamed back, and the store is byte-identical to before the call; cancellation does the same. A crash between the file and the
item leaves an empty sealed file with no item, which reads as `Success(null)` and is repaired by the next `put` or `ensureKey()`,
including a store with `allowUserInteraction = false` on macOS (the delete and add of the repair carry no-UI, so a locked
keychain or a refused delete still fails closed with the file restored). If a rollback that follows a quarantine cannot
move the quarantined file back, the call answers `OperationFailed` whose cause names the quarantine file (the user's bytes are
intact there) and the store reads as empty, a crash state, until the next `put`; it is never reported as the original error.
**A creation
can hold the store's locks while an OS dialog is on screen** (the unlock dialog of macOS with `allowUserInteraction = true`):
other callers answer `Unavailable` after their 10 s wait. With `allowUserInteraction = false` the macOS add and delete carry
`kSecUseAuthenticationUIFail`, and Linux first reads the collection's `Locked` flag and answers `Unavailable` without a prompt.
Reading and verifying an existing key never holds a lock while a call that can prompt is awaited.

**Per-OS errors.**

| Situation | Answer |
|---|---|
| macOS -25308 interaction not allowed, -25299 duplicate on add, -25291 not available | `Unavailable` |
| macOS -128 user cancelled, -25293 auth failed (also a refused delete of a planted item: the file stays byte-identical) | `AccessDenied(platformCode)` |
| macOS -25307 no default keychain, -25294 no such keychain | `Unsupported(NO_KEY_STORE)` |
| macOS -34018 missing entitlement | `Unsupported(MISSING_ENTITLEMENT)` |
| Windows: unprotect fails and the one-byte round trip fails with 1312 | `Unsupported(NO_USER_SESSION)` |
| Windows: unprotect fails and the round trip fails otherwise | `Unavailable` |
| Windows: unprotect fails and the round trip works | key lost (`Undecryptable(null)` for an entry) |
| Linux: neither `DBUS_SESSION_BUS_ADDRESS` nor `$XDG_RUNTIME_DIR/bus` | `Unsupported(NO_USER_SESSION)`, before any native call |
| Linux: no libsecret, libsecret older than 0.19 (no `secret_password_search_sync`), service unknown, D-Bus access denied | `Unsupported(NO_KEY_STORE)` |
| Linux: activation failed, no reply, timed out, collection locked without UI | `Unavailable` |
| Linux: prompt dismissed | `AccessDenied`; a match that stays locked is `AccessDenied` after a dismissed prompt and `Unavailable` without UI |
| a native call past its limit (10 s without UI) | `Unavailable` |
| the binding cannot run (`LinkageError`, `IllegalCallerException`, `SecurityException`) | `Unsupported(NATIVE_ACCESS_UNAVAILABLE)` |
| anything else | `OperationFailed(operation, key, platformCode)`; failures of `ensureKey()` carry `ENSURE_KEY` and `key = null` |

**Locks.** Reads and writes of an encrypted store both take the in-process lock and the cross-process lock (a read must not see
a key being created), under one 10 s budget; a call that cannot get them answers `Unavailable`. A file system that refuses file
locks (see Concurrency above) makes every call answer `OperationFailed` and touch nothing: unlike the plain store, an encrypted
store never degrades. A store file is at most 256 MiB: a `put` whose encoded file would be larger is refused with
`InvalidValue(key)` before any store file, key or item is written or created (the store directory and the lock file may already exist by then, as after any first call that fails; a larger file would be read back as unparsable and quarantined by the
next `put`). The size is worked out by counting, before the value or the entry name is encoded or sealed, so a value (or a name over 65,535 UTF-8 bytes) that cannot fit never allocates its encoded copies; a first `put` into a store that has no file yet is refused the same way, before any key material is asked for (a Linux preflight, the app's provider, a key derivation), when its entry cannot fit even the smallest file of the store's kind; only on Windows is the exact header (a DPAPI blob of its own length) known after DPAPI has produced it, so a value that fits the smallest header but not the real one asks DPAPI first and a failure of that call answers instead of `InvalidValue`; `changeKey` on a file that the new header would push over the limit answers `OperationFailed(CHANGE_KEY)`. The one thing a call does not wait for under the locks is anything slow: the native fetch of an existing
key runs with no lock held, and the next round re-reads the file and uses the key only if the header and key-check are the
ones it was fetched for (at most four such rounds, then `Unavailable`).

**A store file that is a symbolic link whose target does not exist.** A read of such a store finds no file: `get` answers `Success(null)`,
and `remove` and `clear()` change nothing and keep the link. Nothing can be created at the name of a link, so `put` and `ensureKey` answer
`OperationFailed` (cause: an `IOException`) at once, before any key is made, any OS call is made or the app's key provider is asked,
and neither the link nor its missing target is touched. This is a permanent fault of the path, not a retry-later one: re-point or remove
the link and the same instance works. The check asks the store's own configured name as well as the resolved one, so a link whose
target is deleted in the instant between the path resolution and the read is refused the same way and never makes the store create the
target at the far end of the link. (The plain store has no create step, so its first write simply replaces the link by the store
file; it never creates the target.)

**A JDK without AES-GCM or PBKDF2.** A JDK whose provider set cannot do `AES/GCM/NoPadding` or `PBKDF2WithHmacSHA256` (a FIPS-configured
or restricted set) never makes a store call throw an exception: a `put`, `get`, `remove`, `clear()`, `ensureKey()` or `changeKey` that needs the missing
algorithm answers `OperationFailed` (with the provider failure as its cause) and writes, creates and moves nothing; a store with data is never
read as "key lost", and a passphrase is never called wrong (`AccessDenied`) for it. The same instance works once the algorithm is available.
The same holds for a provider that is present and fails. Every JCA use of the desktop code (the Android store has its own Keystore code; AES-GCM, PBKDF2, the SHA-256 of a long file name and of an
OS-key store's identity, the random source that makes every nonce, salt and data key) goes through ONE internal boundary that turns whatever an
engine throws into one typed failure, so no provider failure is a thrown exception or a verdict about the data: a `ProviderException` (a PKCS#11
token error under a FIPS-configured JDK, or the entropy-source failure of NativePRNG, the default `SecureRandom` on macOS and Linux), an AES-GCM
engine without support for additional authenticated data, a failing SHA-256, plain noise from a broken engine, or a `Throwable` that is neither
an `Exception` nor an `Error` (legal in Kotlin, which has no checked exceptions). An `InterruptedException` from a provider is typed too and the
thread's interrupt status is put back, so the work that follows on that thread inside the store call (the thread of the store's
dispatcher: a pool thread under the default `Dispatchers.IO`, the caller's own thread only when the store's dispatcher is `Dispatchers.Unconfined`
or runs the call inline on it) still sees the interrupt; the
caller's own code after the call does not, on whichever thread it resumes (unless its thread was already interrupted when the call reached
it). A store call never leaves an interrupt status on a thread that it found clear: when the call's work on a thread ends (at the end of the
call's block, before any caller is resumed, which matters for a caller on a dispatcher that needs no dispatch such as `Dispatchers.Unconfined`:
kotlinx.coroutines resumes it, and every coroutine it wakes, inline on the store's thread; and at a suspension, so a call that resumes on
another thread is covered on both), the status that the boundary put back is cleared, because the dispatcher's thread is not the library's and kotlinx.coroutines does not clear a worker's status
between two tasks (`Dispatchers.IO` does it only when a worker parks), so a status left behind would refuse the file I/O of the next, unrelated
coroutine on that worker. The interrupt stays visible as the cause (`InterruptedException`) of the typed failure. The one cost is an interrupt that another thread sends to the caller's own thread while a store call runs on it inline (`Dispatchers.Unconfined`, or the caller's own dispatcher) and an interruptible provider is working: the provider consumes it, and the call clears it like any status the boundary put back, because nothing tells the two apart (an `InterruptedException` does not say who interrupted, and keeping it would leave the status on borrowed pool threads), so that caller sees the interrupt only as the cause of the `OperationFailed` it gets back. A status that was already set
when the call reached the thread (an interrupted caller), or that appeared without a provider (another thread interrupted this one), is never
cleared. Only an `InterruptedException` that the provider call throws itself counts: one
that the JDK wraps (an SPI constructor that throws while `getInstance` makes the engine leaves as a `NoSuchAlgorithmException` with it as
the cause) or that another exception carries as its cause is typed like any other failure and leaves the status alone, because a cause can
be an exception that came from another thread and inventing an interrupt is worse than missing one that a provider constructor hid. Whatever the random source had written when it failed is wiped. Two scans
of the build enforce that nothing else of the desktop code touches the JCA: one reads the constant pools of EVERY class entry of the built jvm jar (any case of the `.class` extension, with the JDK's case mapping applied to the name (lower, upper, lower), because a class loader over a directory on a case-insensitive file system loads `X.CLASS` too, and APFS reads `X.claſs` (long s), `X.claß` and `X.claẞ` as `X.class`; the one artifact that ships: commonMain and jvmMain, the `jvmFfm`
output wherever that source set exists, the javac output of Java sources such as `src/jvmMain/java`, and any class packed from the resources or
from a later `from(...)` of the jar task; the build hands the jar to the test, so no directory is discovered or classified and a new source
set, language or input cannot hide, and the test fails when it has no jar, an empty jar, a nested archive or a repeated entry name; a second scan of
the directories the jar is built from backs it for a tree without a jar), so it
sees a use however the source spells it and a call on the random source the boundary hands out (also through `java.util.Random`,
`RandomGenerator` or `asKotlinRandom()`, which no main code uses today) and a type that only a signature names (an array, a generic argument,
a wildcard, the bound of a type parameter: every `Utf8` entry of a class is read for the types it names, which is what a Java class needs, as it has no
Kotlin metadata that names them a second time). The boundary is exempt by its exact class name and by nothing
else: the class has no nested class, a class whose name only starts with `Jca$` (a back-quoted name, a renamed file facade) fails the
scan for that name whatever file it was compiled from (the file name a class carries is only a base name and proves nothing), and a
second class with the boundary's name anywhere else in the jar fails it too. The other scan reads every `.kt` and `.java` file under every
`jvm*` source directory of the module that is not a test source set (`jvmMain`, `jvmFfm` where it exists, a set that does not exist yet; found
by walking `src/`). Neither sees reflection by a string built at run time, or a helper of another module that reaches the JCA
inside its own code, or class bytes that sit under an entry name that is not a class name and are defined by a custom class loader at run time;
the bytecode scan does not flag the `toString()` of a provider's random engine that a caller reaches through `Object`.
The two scans are defence in depth for the maintainers of the module: they stop an accidental direct JCA use and a careless new source set,
they cannot stop repository code that is written on purpose to evade them, and a further evasion of that kind is a documented limit, not a gap to close
with another rule. (A Java source under `src/jvmFfm/java` is not a gap: the build refuses it on a branch that has that source set, because the Java and Kotlin
compile tasks of its compilation disagree on the JVM target, so no such class ships.) The one
thing it never types is an `Error`: the JDK's DRBG `SecureRandom` (the default on Windows, and on Linux wherever `securerandom.source` is not exactly `/dev/random` or
`/dev/urandom`, for example with `-Djava.security.egd=file:/dev/./urandom`) reports a seed source it cannot read as an `InternalError`, a
`VirtualMachineError` that the library does not catch: that call throws it, and nothing is created, moved or held when it does. (The plain store derives its lock-file and temporary-file names from the file name and
uses SHA-256 only for a file name of 232 bytes or more. A failing SHA-256 provider with such a name never makes the factory throw: the
names are computed again by every write, which answers `OperationFailed` with the provider failure as its cause and touches nothing, and works
once the provider does; reads need neither name.)

Only a GCM tag that does not verify means "wrong key or tampered", and only one that carries no provider cause. A PKCS#11 provider reports a
token error during a decryption as a bad-tag exception that has the token's exception as its cause, so the library reads a bad-tag exception
with a cause as a provider failure. The cost is deliberate: under such a provider a genuinely wrong key or a tampered file also answers
`OperationFailed` (never `AccessDenied`, never "key lost", never a quarantine), because the provider attaches a cause to its real tag failures
too. An environment problem is never allowed to delete data, so a store with entries is never replaced because of it. On such a JDK the
way out of a truly lost OS key of an **OS-key store** is `clear()` followed by `put` or `ensureKey()`: `clear()` empties the file without
any key (it keeps the header and the key-check), and a file with no entries has nothing to lose, so a key-check that the provider fails on
reads as "key lost" for it (the same rule as a not-found item) and the next `put` or `ensureKey()` replaces the empty file and the OS item.
A transient token error on an empty store therefore costs a key replacement; another process of the app that still holds the old key
notices (its cached key no longer opens the file), fetches the new key and goes on, as described under "The data key is cached", so the
replacement costs it one fetch and no lock-out. An **app-key store** has no such way: its
`clear()` needs the key the app supplies, so under such a provider it answers `OperationFailed` too; for a key that is really lost there,
see "A forgotten passphrase" (delete the store's files).

**A call on an interrupted thread.** When the store's dispatcher runs a call on a thread whose interrupt status is set (for example
`Dispatchers.Unconfined` called from an interrupted thread), the JDK refuses the file I/O: the call answers `OperationFailed` (cause: an
`IOException` that wraps `ClosedByInterruptException`), writes nothing, leaves no temporary file or lock, keeps the status, and can be
repeated once the status is cleared. With the default `Dispatchers.IO` the I/O runs on a pool thread and an interrupted caller is served
normally; a store call never leaves an interrupt status on that pool thread, so a later call there, or a caller that is resumed inline there, is
not affected by an earlier call whose provider was interrupted. (`runBlocking` on an interrupted thread throws `InterruptedException` before the store answers; that is kotlinx.coroutines
behaviour. A `get`, `remove` or `clear()` of a store whose directory does not exist answers `Success` without any I/O, and a `put` over
the size bound answers `InvalidValue`, whatever the thread's status.)

**Not observed on a real keychain (macOS).** Whether `kSecUseAuthenticationUIFail` applies to `SecItemAdd` and
`SecItemDelete` on the file keychain, whether a locked keychain and an item of another code identity both return -25308
(never -25300), and whether deleting the previous unsigned build's item prompts. The current behaviour: a non-interactive
-25300 is `Unavailable` (for a zero-entry file the repair of the crash state goes ahead without a dialog, as above), and
`allowUserInteraction = false` guarantees "a needed dialog answers `Unavailable`" for the unlock dialog.

**Not observed on a real OS (Windows and Linux).** Only the macOS key store has been run against the real operating system in
this release: the FFM real-store suite (`FfmMacKeychainRealStoreTest`, 9 tests) and the JNA one (`RealKeychainSuiteTest` and
`RealKeychainBreakerR1Test`, 8 tests) on a macOS login keychain, which left no item behind, and the packaging smoke of both
variants (ProGuard-shrunk image, macOS only). The Windows DPAPI binding and the Linux libsecret binding, FFM and JNA alike,
have never run against a real Windows or Linux key store. What is tested, per layer: the store logic above the seam runs against
fake bindings on every OS. The JNA DPAPI binding (`DpapiCallsTest`) and the JNA libsecret binding (`SecretServiceCallsTest`) run
against scripted fake native libraries; the JNA backend question also ran against a real GLib on the Mac, with libsecret itself
replaced. The FFM libsecret binding is tested for loading and symbol resolution against the export table of a real libsecret, for
a `clear` call that reaches stubbed libsecret functions, and for the backend and default-collection questions against a fake
GLib; no test executes its `store` and `lookup` calls or its struct layouts. The FFM DPAPI binding has no test that executes it
at all (it can be constructed only on Windows). Nothing ran on a real Windows or Linux key store. Three further runs have not been made: the old-libsecret case (libsecret older than 0.19,
the Rocky Linux 8 run of `FfmSecretServiceOldLibsecretRealStoreTest` and its JNA counterpart), the Linux Secret Service
scenarios with no bus and with no service (`-Pkmptoolkit.secretstore.scenario=nobus` and `noservice` of the JNA suite), and the
Windows-only cross-process lock test `CrossProcessLockWindowsAclRound5Test`. The packaging smoke has not been run on Windows or Linux either, and the
`FfmSecretService$BackendWait` keep rule and `-keepattributes Exceptions` have no proof in it. Reading is not running: during
development the Linux binding bound a function that no real libsecret exports, and only a reading of the headers found it. Treat
both desktop key stores as unverified on their own operating system until the commands of steps 2 to 4 of `RELEASING.md` have been
run there. (The owner-only DACL tests of `kmptoolkit-files`, the file layer under the stores, were run on Windows.)

#### `probeDesktopKeyStore`

`probeDesktopKeyStore(options)` answers which key store a secure store would use now: `MACOS_FILE_KEYCHAIN`, `WINDOWS_DPAPI`,
`LINUX_SECRET_SERVICE` or `LINUX_SECRET_PORTAL` (only when libsecret actually selected the portal), or the typed reason there is
none. It never prompts and never reads, creates or deletes a key (macOS: an attribute-only query with the UI suppressed; Windows:
one throwaway byte protected and unprotected; Linux: session check, then the default collection's `Locked` flag and the backend
check), and every native call is limited to 10 s, so it answers even when the OS hangs. A locked macOS keychain or Linux
collection is a success when `allowUserInteraction` is `true` and `Unavailable` when it is `false`. A failure outside the typed
answers is `OperationFailed(ENSURE_KEY, key = null)`. The probe says which key store a secure store would use, not that a store will
work: it makes no cipher call, so a JDK without AES-GCM or PBKDF2 still probes as available while every create answers `OperationFailed`.

#### The app-key store

No OS call, no binding, no native thread: it works on every OS and on JDK 21 without the JNA artifact. The data key is wrapped by
a key derived from what your app provides.

- **Open order.** The header's iteration count is checked first (outside 600,000 to 10,000,000, including 2^32-1, is
  `Undecryptable(null)` at once: no derivation, no provider call). Then the provider is called, the key-encryption key is derived
  (a passphrase: PBKDF2-HMAC-SHA256 over the NFC text with the header's salt and iteration count; a raw key: the key itself) and the
  data key is unwrapped. An unwrap failure is `AccessDenied` (the wrong key, never `Undecryptable`); an unwrap that works with a
  failing key-check is `Undecryptable(null)` (corruption).
- **Provider outcomes.** A returned wrong key, an empty passphrase, a passphrase with an **unpaired UTF-16 surrogate** (it has no
  UTF-8 form, and the JDK would silently turn it into `?`, so two different passphrases would open one store) or a raw key that is
  not 32 bytes is `AccessDenied`; the cause never contains the secret. A provider that throws is `Unavailable(cause)`;
  `CancellationException` propagates. The provider is called at most once per operation, and every array it returned is wiped
  as soon as it has been used, so it must return a fresh array on every call. Wiping is best effort and stops where the JDK stops. The arrays this library makes (the NFC copy of
  the passphrase, its UTF-8 encoding, the derived key) are wiped as soon as they are used, the fresh data key of a create or a re-key and
  the data key unwrapped from a file are wiped however the operation ends (success, a typed failure such as a failing crypto provider,
  or cancellation), and every UTF-8 encoding is written
  once into an array of exactly its size, so no larger copy of the library's own encodings is dropped unwiped. But the JDK's
  PBKDF2 implementation keeps copies that no code outside the JDK can wipe: its key object keeps the passphrase characters and
  the derived key-encryption key until the object is garbage collected, and its HMAC keeps the passphrase's bytes in a masked
  form (the bytes XOR a fixed constant, which is as good as the passphrase for this derivation; a passphrase over 64 bytes
  leaves its SHA-256 the same way) that the JDK never clears, not even after a collection. The JDK's own UTF-8 conversion of
  the passphrase can also leave a partial, unwiped copy when it has to grow its buffer (non-ASCII text: a single two-byte
  character in a short passphrase is enough, since the buffer is sized for one byte per character). That holds for **every**
  passphrase, ASCII included (the conversion copy only for non-ASCII text), so the heap holds these copies besides the wiped
  arrays: the first two until a collection, the masked HMAC pads and the partial conversion copy until the memory is reused. A passphrase with any character from U+0300 up
  (Cyrillic, Arabic, CJK, a combining mark, an emoji) additionally passes through immutable `String`s made by the JDK's
  normalizer (a copy of the input and the result), which cannot be wiped either (the JDK has no normalizer that works on a
  caller-owned buffer); a passphrase in which every character is below U+0300 (ASCII, Latin-1 and Latin Extended: the usual
  typed text, which is already NFC) is only copied into an array and spares just that part. A re-key with the key object the instance already uses asks its provider once.
- **Every operation verifies the key first**, a `get` of an absent key and `clear()` included, on an existing file: a wrong
  passphrase never reads as "absent", and a wrong key never changes a byte. With no file there is nothing to verify: `get`,
  `remove` and `clear()` answer `Success` without calling the provider.
- **The provider and PBKDF2 run with no lock held.** A slow provider (a password dialog) or a 10 000 000-iteration derivation
  never makes another caller wait out its 10 s budget; the round that needs the key says so, the locks are released, and the
  next round re-reads the file and uses the derived key only if the header and key-check are the ones it was derived for.
- **The key cache is per instance and bound to the exact header bytes** (kind, salt, iterations, wrapped key). Another instance
  over the same file never shares it: an instance built with the wrong key gets `AccessDenied` while another instance is open and
  unlocked, and an instance that holds the old key gets `AccessDenied` after another instance's `changeKey`.
- **`changeKey(newKey)`** verifies the current key, asks the new provider (validated like any provider; the new key being unusable is
  `AccessDenied` and changes nothing), then re-encrypts every value under a fresh data key wrapped by the new key with a new salt and
  key-check, and replaces the file atomically; a crash leaves the old file or the new one, both complete. The instance is bound to the
  new key afterwards (its `protection` follows the new key's type). A value that cannot be decrypted with the current key makes
  `changeKey` answer `Undecryptable(key)` and change nothing. Copies of the file taken before the change stay readable with the old
  key (they are not re-encrypted). On an absent store `changeKey` only binds the instance to the new key. A store of the other key type
  than the instance's key (a passphrase file opened with a raw key, or the other way round) is a key that cannot open it:
  `AccessDenied` on every operation, nothing moved or changed.
- **A forgotten passphrase** has no reset in the API: delete the store's files and start over.

## Threat model

Who can do what to a store's data, per platform and store. The actors:

- **O**: another OS user of the machine.
- **C**: an offline copy: a stolen disk, a backup, a sync history.
- **S**: another program of the same user.
- **P**: code inside the app's own process.
- **W**: something that can write the store's files but cannot run code as the user: a sync client, a restored backup, a sandboxed process with file
  access, another user given write access to the directory.
- **A**: an administrator or root of the running machine.

| Store | O | C | S | P | W | A |
|---|---|---|---|---|---|---|
| Android Keystore store (`OS_KEY_STORE_APP_ISOLATED`) | stopped | stopped, except copies the app opted into (a backup that carries the preferences file has no key) | stopped | not stopped | can delete or roll back the preferences file | not stopped |
| iOS Keychain store (`OS_KEY_STORE_APP_ISOLATED`) | stopped | stopped, **except** copies the app opted into: an `accessibility` without `THIS_DEVICE_ONLY` lets encrypted device backups carry the items, and `synchronizable` puts them in iCloud Keychain | stopped | not stopped | not applicable (no app-visible file) | not stopped |
| Desktop OS-key, macOS file keychain (`OS_KEY_STORE_USER_SCOPED`) | stopped | stopped while the login password protects the keychain | **behind a prompt** the user may allow; every `java -jar` tool on one JDK shares one code identity | not stopped | can roll back or delete the file; cannot redirect the store to another key (below) | not stopped while the user is logged in |
| Desktop OS-key, Windows DPAPI (`OS_KEY_STORE_USER_SCOPED`) | stopped | stopped while the account has a password; a domain's DPAPI backup key opens blobs offline | **not stopped**: a same-user process can call DPAPI, so it can read and also replace the key | not stopped | can roll back or delete the file | not stopped |
| Desktop OS-key, Linux Secret Service (`OS_KEY_STORE_USER_SCOPED`) | stopped | stopped while the login keyring is encrypted with a real password | **not stopped** while the collection is unlocked: a same-user process can read and write the item | not stopped | can roll back or delete the file | not stopped |
| Desktop passphrase store (`PASSPHRASE`) | stopped | stopped as long as the passphrase is strong and not stored | stopped while the passphrase is strong and not stored, and while no such program runs when it is typed or the store is open; on Windows and Linux a same-user program can usually capture keystrokes or read the app's memory | not stopped | can roll back or delete the file | not stopped while the store is open |
| Desktop raw-key store (`APP_PROVIDED_KEY`) | exactly as strong as the key's home | | | | | |
| Plain stores (any platform) | the file is owner-only on desktop (macOS: the mode only; an inheritable ACL entry of the parent is still inherited, see Permissions under Desktop); Android and iOS isolate app data | not stopped | not stopped on desktop | not stopped | can read, change and delete | not stopped |

Reading the matrix:

- **"Stopped" for C holds only while the login secret protects the OS store.** A Windows account without a password, a login keyring with an empty password (common with
  auto-login; the keyring is unencrypted on disk) or a weak login password lets an offline copy be opened. On a domain machine the domain's DPAPI backup key opens blobs offline.
- **Windows and Linux do not stop S.** A same-user process can call DPAPI, or write a Secret Service item, so S can read the key and also replace it. The macOS file keychain puts S behind an access prompt that the
  user may allow. The macOS data-protection keychain, which would stop S, is not offered in 6.0.0. A secret that must resist S belongs in a passphrase the user types, in a raw key kept somewhere S cannot read, or on
  Android and iOS, where the platform isolates apps.
- **Nothing here stops P**, code inside your own process, and nothing stops A while the user is logged in.
- **W can roll the store back or delete it** (a restored backup, a sync client replacing the file with an older copy): the library does not protect against whole-file rollback. What W cannot do is point a store at the
  key of another: the identity of an OS-key store is the real path of its file, a header whose fingerprint names another identity is "key lost", and a file copied into another directory is a store whose key is lost, never one
  that opens another store's key. That holds against W everywhere and against S on macOS (behind the access prompt); on Windows and Linux S can already read and replace the key. Keep the store's directory owner-only: others who
  can write it become W (the library never changes an existing directory).
- **The passphrase store** is as strong as the passphrase. The raw-key store is exactly as strong as wherever the key lives.
- **Rejected key sources.** The library offers no key derived from machine facts (a hostname, a hardware id: the machine is not a secret from the machine), no key stored beside the ciphertext (the consumer-side defect this module
  was built to end), no key readable by permission alone, and no insecure, development or automatic fallback: a store that cannot get its key is a typed error, never a weaker store.

## Packaging and runtime (desktop)

| Runtime | The OS-key store | The app-key and plain stores |
|---|---|---|
| JDK 22 and newer | the FFM binding in `kmptoolkit-storage` (a JNA artifact on the classpath is ignored) | work |
| JDK 21 with `kmptoolkit-storage-jna` | the JNA binding | work |
| JDK 21 without it | `Unsupported(UNSUPPORTED_RUNTIME)` on every call | work |

- **Native access.** Pass `--enable-native-access=ALL-UNNAMED` (JEP 454 for FFM from JDK 22, JEP 472 for JNA from JDK 24; harmless on JDK 21). `--illegal-native-access=deny` makes the OS-key store answer
  `Unsupported(NATIVE_ACCESS_UNAVAILABLE)`.
- **Shrinkers.** `kmptoolkit-storage` and `kmptoolkit-storage-jna` ship their ProGuard and R8 rules in `META-INF/proguard/`. R8 reads that folder from the jar; ProGuard, which a Compose Desktop release build uses, does not: give it the `.pro` files yourself (the Compose Desktop plugin takes them in `buildTypes.release.proguard.configurationFiles`). Copy them by hand for any tool that ignores that folder:
  the FFM binding is loaded by its fixed class name and a libsecret callback is found by name (`kmptoolkit-storage.pro`); the JNA binding class, its `Library` and `Callback` interfaces, the `Exceptions` attribute
  (without it every DPAPI failure reads as a generic one and "no user session" is never seen) and JNA's own classes must be kept (`kmptoolkit-storage-jna.pro`).
- **`jlink` and `jpackage` runtime images.** Include `jdk.security.auth`: the library reads the process token's user through `com.sun.security.auth.module.NTSystem` (by reflection) to build the Windows owner-only ACL, and without
  the module every owner-only write fails closed on Windows.
- **JNA and notarisation.** `kmptoolkit-storage-jna` carries about 30 prebuilt `libjnidispatch` binaries and extracts one to a temporary directory on first use (set `jna.tmpdir` where the temporary directory is `noexec`). A notarised macOS
  app that adds the artifact must sign the nested `libjnidispatch.jnilib`. An app that also has plain `jna` (OSHI, Testcontainers) gets duplicate `com.sun.jna` classes: exclude `net.java.dev.jna:jna` or `jna-jpms`, one of the two.
- **Roaming profiles and DPAPI.** The Windows data key is a DPAPI blob inside the store file, meaningful only together with the logon credentials of the user on the machine that made it. Keep the store's directory in the local
  application data (`%LOCALAPPDATA%`), not in a roaming profile: a roamed copy is a store whose blob may not unwrap (`Undecryptable(null)`). A store that must follow a user across machines should be a passphrase store.
- **Network file systems** (NFS, SMB) grant or refuse file locks unreliably, so cross-process exclusion is not guaranteed there. Creation is file-first (only the process that won the atomic creation of the file ever replaces an OS key item), which
  keeps a lost lock from replacing another process's key; keep a store on a local volume all the same.
- **Orphan key items.** When a store's directory is deleted or moved by hand, the macOS keychain item or the Linux Secret Service item made for it stays: the library never deletes an item for a file it cannot see (and never deletes
  quarantined files). Remove an orphan with Keychain Access (search for the service `<name>.kmptoolkit.securestorage`) or Seahorse (the `service` attribute); Windows has no OS item to orphan.
- **Quarantine files.** A file that cannot be used is moved aside as `<file>.undecryptable-<UTC time>` (never deleted by the library). It holds the user's old bytes: keep or delete it deliberately.

## Threading

Every call is a `suspend` function that runs its platform work on `Dispatchers.IO`, so it is safe to
call from the main thread and from any number of coroutines at once:

- **Android.** `SharedPreferences` reads block on a file's first load, and `commit()` writes to disk;
  both run on the I/O dispatcher. Key resolution for the secure store runs under the process-wide
  lock described above. The resolved key is cached per alias for the whole process, not per store
  instance, so every store over one alias uses the same key handle. A key the platform rejects
  (`InvalidKeyException`) is dropped from that cache and looked up again once — if another instance
  replaced an unrecoverable key meanwhile, the next use picks the new one up instead of failing until
  the process restarts.
  A value that ends in a line break is stored by the plain store with one U+E000 appended, because
  the framework's XML writer indents after a trailing line break; the store removes it on read. Code
  reading the preferences file directly sees it. A value an older version stored that itself ended in `\n` followed
  by U+E000 reads one marker shorter; the two cannot be told apart.
- **iOS.** `NSUserDefaults` and Keychain calls go through `cfprefsd` and `securityd`, both IPC. Two
  writers adding the same Keychain item at once — two coroutines, or an app extension sharing the
  access group — make the loser's `SecItemAdd` fail with `errSecDuplicateItem`; the store then
  updates the item instead, so neither write reports a failure. The store holds no lock and no state, so
  a call waiting on a user-presence sheet blocks no other call, and cancelling it dismisses the sheet.
- **Desktop.** Instances over the same file share a coroutine lock (`KeyedMutex` of `kmptoolkit-files`), so their read-modify-write
  cycles over the file never interleave (a read does not take it); a write then takes the cross-process file lock (see "Concurrency" above), the only
  thing it ever waits for while holding the in-process lock, within the same 10 s budget as the wait for the in-process lock itself, and cancellable. Reads take neither lock. The lock is keyed by the path in Unicode NFC with the full
  case mapping (`ß`, `ẞ` and `ss`, the Greek sigma forms, `Settings` and `settings` share it), so two
  spellings of one name share it on a volume that folds case (macOS, Windows); on a case-sensitive volume they are two files behind one lock. A file that
  cannot be parsed, including one that is not valid UTF-8, fails every operation on it, writes included, and is never replaced; `clear()` is
  the way out, and a `DeviceIdProvider` over such a file yields a new id per call until then.

A secure-store call is still a cipher round trip on Android and an IPC hop to `securityd` on iOS:
fine at startup, wrong in a loop or per list item.
