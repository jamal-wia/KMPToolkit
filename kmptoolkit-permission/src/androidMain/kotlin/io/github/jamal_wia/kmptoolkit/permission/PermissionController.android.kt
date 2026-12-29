package io.github.jamal_wia.kmptoolkit.permission

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.location.LocationManager
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.location.LocationManagerCompat
import io.github.jamal_wia.kmptoolkit.activity.ActivityAccess
import io.github.jamal_wia.kmptoolkit.activity.ActivitySubscription
import io.github.jamal_wia.kmptoolkit.activity.SystemScreenKind
import io.github.jamal_wia.kmptoolkit.activity.SystemScreenLauncher
import io.github.jamal_wia.kmptoolkit.activity.SystemScreenRequest
import io.github.jamal_wia.kmptoolkit.logging.Logger
import io.github.jamal_wia.kmptoolkit.logging.NoopLogger
import io.github.jamal_wia.kmptoolkit.logging.d
import io.github.jamal_wia.kmptoolkit.logging.w
import io.github.jamal_wia.kmptoolkit.storage.KeyValueStorage
import io.github.jamal_wia.kmptoolkit.storage.StorageResult
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What [AndroidPermissionController.launchForResult] delivers for a request the library's own host ended
 * as interrupted. Never a result code a system screen produces (those are `RESULT_OK`, `RESULT_CANCELED`
 * and small positive custom codes).
 */
private const val INTERRUPTED: Int = Int.MIN_VALUE

/**
 * The entries with a dialog of their own that [AndroidPermissionController.coveredBy] can share a learned
 * refusal with: the catalog's, which is all anyone can know of ahead of time.
 */
private val MIRRORABLE_ENTRIES: List<Permission> = CommonPermission.entries + listOf(
    AndroidPermission.NearbyWifiDevices,
    AndroidPermission.LocalNetwork,
    AndroidPermission.BodySensors,
    AndroidPermission.BodySensorsBackground,
)

/** How every Health Connect permission's name starts. */
private const val HEALTH_PERMISSION_PREFIX: String = "android.permission.health."

/** The value written under a [rationaleSeenKey]. Its presence is the flag; the text is for a human reading a dump. */
private const val FLAG_SET: String = "true"

/**
 * The value this version writes under an [askedKey].
 *
 * Deliberately not [LEGACY_ASKED]: an asked flag written by 1.3.x or earlier was written without the
 * refusal flag next to it, so for such a flag "never refused" is unknown rather than known. Telling
 * the two apart by value is what lets a permission those versions recorded as permanently denied stay
 * permanently denied, instead of turning into a request that returns at once forever.
 */
private const val ASKED: String = "dialog-shown"

/** The value versions before 1.5.0 wrote under an [askedKey]. */
private const val LEGACY_ASKED: String = "true"

/**
 * Creates the Android [PermissionController].
 *
 * Every collaborator but [context] and [storage] has a default, and each exists for a reason:
 *
 * - **[storage]** holds two flags per runtime permission. Android cannot distinguish "never asked",
 *   "dismissed" and "permanently denied" on its own — all three look identical through its API — and
 *   without them a first-run app, or a user who backed out of the dialog, is sent to settings for a
 *   permission the system would still happily ask for. See [AndroidPermissionConfig].
 * - **[activityAccess]** answers `shouldShowRequestPermissionRationale`, which only an `Activity` can
 *   answer, tells the controller when the user is back from a Settings screen, and is where screens
 *   open from. The default tracks activities itself; it must then be created in
 *   `Application.onCreate`, because a tracker created after the first activity resumed does not know
 *   that activity until it resumes again. Pass your app's own access to narrow it to your activities.
 *   Every controller built without one shares one tracker per `Application`, registered on first use and
 *   never released, so building a controller per screen adds no callbacks.
 *   Do not `release()` the access while the controller is still in use: over a released access no
 *   resume ever arrives, so a special-access request waits until its caller is cancelled, and later
 *   requests wait behind it.
 * - **[host]** shows the system dialog and the screens that answer with a result. The default,
 *   [ActivityResultPermissionRequestHost] on [activityAccess], needs no wiring and survives an activity
 *   recreated while a dialog is up; pass your own [PermissionRequestHost] if your app already owns that
 *   plumbing. The controller always calls it on the main thread.
 * - **[systemScreenLauncher]** decides how Settings screens open. The default,
 *   `SystemScreenLauncher.callerTask(activityAccess)`, opens them from the resumed activity on your
 *   task, and in a task of their own with no activity resumed. A lock-task (kiosk) app passes
 *   `SystemScreenLauncher.SeparateTask` or its own launcher — see `kmptoolkit-activity`.
 *
 * Every screen the controller opens — a special access's page, a page from
 * [PermissionController.openSettings] or [PermissionController.openServiceSettings] — reaches
 * [systemScreenLauncher] as exactly one [SystemScreenRequest], with one or more candidate intents,
 * most specific first, without launch flags. Its `kind` is a [PermissionScreen] naming the
 * permission, or for a device service a [ServiceSettingsScreen] naming the service. A launcher that
 * returns `false` or throws is logged, and the call reports nothing opened.
 *
 * The controller declares no permission of its own; every permission it can request must be in
 * **your** `AndroidManifest.xml`, or it reads [PermissionStatus.Unavailable] and a request shows
 * nothing. See `docs/kmptoolkit-permission/05-platform-notes.md`.
 *
 * @param context any `Context`; its application context is what gets retained.
 * @param logger where a dialog that could not be shown, an undeclared permission, an unreadable flag
 *   or a screen that could not be opened is reported.
 */
public fun createPermissionController(
    context: Context,
    storage: KeyValueStorage,
    activityAccess: ActivityAccess = SharedActivityAccess.forApplication(context.applicationContext as Application),
    host: PermissionRequestHost = ActivityResultPermissionRequestHost(activityAccess),
    systemScreenLauncher: SystemScreenLauncher = SystemScreenLauncher.callerTask(activityAccess),
    config: AndroidPermissionConfig = AndroidPermissionConfig(),
    logger: Logger = NoopLogger,
): PermissionController {
    val applicationContext: Context = context.applicationContext
    val declared: Set<String>? by lazy { applicationContext.declaredPermissions(logger) }
    return AndroidPermissionController(
        context = applicationContext,
        host = host,
        storage = storage,
        keyPrefix = config.resolveKeyPrefix(applicationContext.packageName),
        logger = logger,
        sdkInt = Build.VERSION.SDK_INT,
        targetSdk = applicationContext.applicationInfo.targetSdkVersion,
        protectionOf = { androidPermission -> applicationContext.protectionOf(androidPermission) },
        shouldShowRationale = { androidPermission ->
            activityAccess.withActivity { activity ->
                activity.shouldShowRequestPermissionRationale(androidPermission)
            }
        },
        awaitActivity = { activityAccess.awaitResumed(RESUME_WAIT) },
        awaitLaunchable = { activityAccess.awaitResumed(RESUME_WAIT) },
        addResumedListener = { listener -> activityAccess.addOnActivityResumedListener { listener() } },
        launchScreen = systemScreenLauncher::launch,
        disavowsLocationForScan = { applicationContext.declaresScanNeverForLocation(logger) },
        declaredPermissions = { declared },
        isRevokedByPolicy = { androidPermission ->
            applicationContext.packageManager.isPermissionRevokedByPolicy(androidPermission, applicationContext.packageName)
        },
        notificationsEnabled = { NotificationManagerCompat.from(applicationContext).areNotificationsEnabled() },
        specialAccesses = SpecialAccesses(applicationContext, logger) { declared },
        resultGrants = ResultGrants(applicationContext, logger),
    )
}

/**
 * The Settings screen for [permission], as the `kind` of every [SystemScreenRequest] the Android
 * [PermissionController] hands its `SystemScreenLauncher` — a special access's own page, and every
 * page [PermissionController.openSettings] opens. A launcher can match one screen by equality:
 *
 * ```kotlin
 * when (request.kind) {
 *     PermissionScreen(AndroidPermission.Overlay) -> ...
 *     is PermissionScreen -> ...
 *     else -> ...
 * }
 * ```
 */
public data class PermissionScreen(
    /** The permission whose Settings screen this is. */
    public val permission: Permission,
) : SystemScreenKind

/**
 * The screen that turns [service] on, as the `kind` of the [SystemScreenRequest] that
 * [PermissionController.openServiceSettings] hands the `SystemScreenLauncher`.
 *
 * For [DeviceService.Location] the candidate is the location settings screen. For
 * [DeviceService.Bluetooth] the candidates are the in-place "turn on Bluetooth" prompt
 * (`BluetoothAdapter.ACTION_REQUEST_ENABLE`) and then the Bluetooth settings screen. For
 * [DeviceService.Nfc] they are the in-place NFC panel (`Settings.Panel.ACTION_NFC`, Android 10+) and then
 * the NFC settings screen.
 */
public data class ServiceSettingsScreen(
    /** The device service this screen turns on. */
    public val service: DeviceService,
) : SystemScreenKind

/** A radio's switch (Bluetooth, NFC), as far as [AndroidPermissionController.availability] reads it. */
internal enum class RadioState { On, Off }

/** A notification channel as [AndroidPermissionController.availability] reads it. */
internal enum class ChannelState {
    /** No channel with that id: nothing the user switched off. */
    Missing,
    On,

    /** The channel is switched off. */
    Off,

    /** The channel's group is switched off (Android 9+), whatever the channel's own switch says. */
    GroupOff,
}

/** The radio's state, or `null` when the device has no Bluetooth adapter. */
@SuppressLint("MissingPermission") // BLUETOOTH below API 31 is the app's to declare; a refusal is caught.
private fun Context.bluetoothState(): RadioState? {
    val adapter: BluetoothAdapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        ?: return null
    return if (adapter.isEnabled) RadioState.On else RadioState.Off
}

/** The NFC switch, or `null` when the device has no NFC adapter. Needs no permission. */
private fun Context.nfcState(): RadioState? {
    val adapter: NfcAdapter = NfcAdapter.getDefaultAdapter(this) ?: return null
    return if (adapter.isEnabled) RadioState.On else RadioState.Off
}

/**
 * The app's channel [channelId]; needs no permission. [ChannelState.On] below Android 8, which has no
 * channels. The "muted" rule is the one `kmptoolkit-notification` posts by (`Notifier.android.kt`,
 * `isBlocked`), repeated here because that module depends on this one and not the other way round.
 */
private fun Context.channelState(channelId: String): ChannelState {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return ChannelState.On
    val manager: NotificationManager =
        getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return ChannelState.On
    val channel: NotificationChannel = manager.getNotificationChannel(channelId) ?: return ChannelState.Missing
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val groupId: String? = channel.group
        if (groupId != null && manager.getNotificationChannelGroup(groupId)?.isBlocked == true) {
            return ChannelState.GroupOff
        }
    }
    return if (channel.importance == NotificationManager.IMPORTANCE_NONE) ChannelState.Off else ChannelState.On
}

/** `true` when there is no location manager to ask: nothing then says the service is off. */
private fun Context.isLocationServiceEnabled(): Boolean {
    val manager: LocationManager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return true
    return LocationManagerCompat.isLocationEnabled(manager)
}

/**
 * The permissions this app's manifest declares, or `null` when they cannot be read — in which case
 * nothing is treated as undeclared.
 */
internal fun Context.declaredPermissions(logger: Logger): Set<String>? = try {
    @Suppress("DEPRECATION") // The flags overload is API 33+.
    val info: PackageInfo = packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
    info.requestedPermissions?.toSet().orEmpty()
} catch (cause: Exception) {
    logger.w(cause) { "Could not read this app's declared permissions" }
    null
}

/**
 * [androidPermission]'s protection level on this device, or `null` when the device does not know it.
 */
internal fun Context.protectionOf(androidPermission: String): Protection? {
    val info: PermissionInfo = try {
        packageManager.getPermissionInfo(androidPermission, 0)
    } catch (_: PackageManager.NameNotFoundException) {
        return null
    }
    val base: Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.protection
        } else {
            @Suppress("DEPRECATION") // getProtection() is API 28+.
            info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE
        }
    return if (base == PermissionInfo.PROTECTION_DANGEROUS) Protection.Dangerous else Protection.Other
}

/**
 * Whether this app's manifest declares `BLUETOOTH_SCAN` with `android:usesPermissionFlags="neverForLocation"`.
 *
 * Android reads the same flag, from the same `PackageInfo`, to decide whether a scan's results need fine
 * location as well; `false` when the permission is not declared at all, or on an API level without
 * the flag (below 31, where it is never asked).
 */
internal fun Context.declaresScanNeverForLocation(logger: Logger): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
    return try {
        @Suppress("DEPRECATION") // The flags overload is API 33+; this one is what API 31 and 32 have.
        val info: PackageInfo = packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
        val index: Int = info.requestedPermissions?.indexOf(Manifest.permission.BLUETOOTH_SCAN) ?: -1
        val flags: Int = info.requestedPermissionsFlags?.getOrNull(index) ?: 0
        index >= 0 && flags and PackageInfo.REQUESTED_PERMISSION_NEVER_FOR_LOCATION != 0
    } catch (cause: Exception) {
        logger.w(cause) { "Could not read this app's declared permissions" }
        false
    }
}

/**
 * How long a request waits, after the dialog answered, for the activity to be resumed again so the
 * rationale can be read. The answer is delivered just before `onResume`; this covers a caller whose
 * continuation runs in that gap, and is long enough for any real resume and short enough that a
 * backgrounded app does not keep the caller waiting.
 */
private val RESUME_WAIT: Duration = 1.seconds

/**
 * How long a request queued behind a cancelled request waits for that request's system dialog, which
 * stays on screen, to be answered. A user can take a while over a dialog, but a caller must not hang
 * on one for ever; past this the request fails like a refused launch (status unchanged, nothing shown).
 */
private val STALE_DIALOG_TIMEOUT: Duration = 30.seconds

/** Suspends until an activity is resumed (at once if one is), or [timeout] passes; `false` on the timeout. */
private suspend fun ActivityAccess.awaitResumed(timeout: Duration): Boolean {
    var subscription: ActivitySubscription? = null
    try {
        return withTimeoutOrNull(timeout) {
            suspendCancellableCoroutine { continuation ->
                // The listener fires synchronously, from inside this call, when an activity is already
                // resumed; resuming the continuation from there is fine, and the guard keeps a later
                // resume from resuming it twice.
                subscription = addOnActivityResumedListener {
                    if (continuation.isActive) continuation.resume(Unit)
                }
            }
        } != null
    } finally {
        subscription?.cancel()
    }
}

/**
 * Android's [PermissionController].
 *
 * Internal, and constructed with lambdas rather than an [ActivityAccess], so that every branch of
 * the status logic — including the ones that depend on an `Activity`, on the manifest and on the API
 * level — is reachable from a Robolectric unit test without an activity or an SDK switch.
 *
 * The runtime status logic, which is Android's own dialog policy read back through the one question it
 * answers (`shouldShowRequestPermissionRationale`) plus two remembered facts:
 *
 * - **Granted** (or **Limited**) is a grant, and a grant clears both facts, so a permission the user
 *   later revokes (or that Android auto-resets for an unused app) reads as never asked again — right,
 *   because the dialog will appear for it again.
 * - **Undeclared** in the manifest is [PermissionStatus.Unavailable]: the dialog would never appear.
 * - **Revoked by a device policy** is [PermissionStatus.Restricted].
 * - **Rationale `true`** is a refusal after which the dialog still appears: `Denied(explainFirst = true)`.
 *   It is also the only reliable sign that the user has *refused* the permission through the dialog,
 *   so it is remembered ("rationale seen").
 * - **Rationale `false`, asked, and a refusal remembered** is a permanent refusal — the second
 *   "Don't allow" on Android 11+, "Don't ask again" before it. So is an asked flag written by a
 *   version before 1.5.0, which recorded no refusals and read every such state as permanent.
 * - **Rationale `false`, asked, but never refused** is a dialog the user dismissed. On Android 11+ that
 *   is not a refusal at all and the dialog appears again, so it reads `NotDetermined`.
 * - **Rationale `false`, never asked** is a permission we have simply never asked for.
 * - **No activity to ask** decides nothing permanent: `NotDetermined` if never asked, `Denied(false)`
 *   otherwise. The answer is read again, with an activity, on the next call.
 *
 * What this cannot see, and neither can any app: a permission the user set to "Don't allow" in system
 * settings before the app ever asked. Android then refuses without a dialog and without a rationale,
 * which reads exactly like a dismissal — `NotDetermined`, with a request that returns at once.
 */
internal class AndroidPermissionController(
    private val context: Context,
    private val host: PermissionRequestHost,
    private val storage: KeyValueStorage,
    private val keyPrefix: String,
    private val logger: Logger,
    private val sdkInt: Int,
    /** The app's `targetSdkVersion`, which decides whether some permissions exist for it at all. */
    private val targetSdk: Int,
    /** A raw permission's protection level, `null` when the device does not know it. */
    protectionOf: (String) -> Protection?,
    /** `null` when there is no activity to ask right now. */
    shouldShowRationale: (String) -> Boolean?,
    /** Suspends, briefly and at most once per call, until an activity can be asked. */
    private val awaitActivity: suspend () -> Unit,
    /**
     * Suspends until an activity of the app is resumed (at once when one is), at most one bound; `true`
     * when one is, `false` on the timeout. System UI is launched only after this.
     */
    private val awaitLaunchable: suspend () -> Boolean,
    /** Calls the listener on every activity resume — at once, if one is resumed — until cancelled. */
    private val addResumedListener: (() -> Unit) -> ActivitySubscription,
    /** Opens a screen; `false` if nothing opened. May throw. */
    private val launchScreen: (SystemScreenRequest) -> Boolean,
    /**
     * Whether the manifest declares `BLUETOOTH_SCAN` with `neverForLocation`. Read at most once: a
     * manifest does not change while the app runs.
     */
    disavowsLocationForScan: () -> Boolean,
    /** The manifest's declared permissions; `null` when unreadable, which filters nothing. */
    private val declaredPermissions: () -> Set<String>?,
    /** Whether a device policy has revoked the Android permission. */
    isRevokedByPolicy: (String) -> Boolean,
    /** Whether the app's notifications are switched on — the pre-API-33 notification status. */
    notificationsEnabled: () -> Boolean,
    private val specialAccesses: SpecialAccesses,
    private val resultGrants: ResultGrants,
    /**
     * How long a request waits for the dialog of a cancelled earlier request to be answered before its
     * own launch is attempted; see [staleDialog].
     */
    private val staleDialogTimeout: Duration = STALE_DIALOG_TIMEOUT,
    /** Whether the device has a `PackageManager.FEATURE_*`. May throw. */
    private val hasSystemFeature: (String) -> Boolean = { feature -> context.packageManager.hasSystemFeature(feature) },
    /** Whether location services are on. May throw. */
    private val locationEnabled: () -> Boolean = { context.isLocationServiceEnabled() },
    /** The Bluetooth radio's state, `null` with no adapter. May throw. */
    private val bluetoothState: () -> RadioState? = { context.bluetoothState() },
    /** The NFC switch, `null` with no adapter. May throw. */
    private val nfcState: () -> RadioState? = { context.nfcState() },
    /** The app's notification channel by id. May throw. */
    private val channelState: (String) -> ChannelState = { channelId -> context.channelState(channelId) },
) : PermissionController {

    /**
     * The waits one call makes, however many permissions it covers: a batch of refused permissions in a
     * backgrounded app waits once for the rationale ([rationale]), and once for a resumed activity before
     * it launches system UI ([launchTimedOut] marks that the wait already timed out, so later launches of
     * the call go on at once instead of each costing a bound).
     */
    private class CallWaits {
        val rationale: MutableStateFlow<Boolean> = MutableStateFlow(false)
        val launchTimedOut: MutableStateFlow<Boolean> = MutableStateFlow(false)
    }

    /** A permission whose request just resolved, so every [observe] of it re-reads at once. */
    private val requestsResolved: MutableSharedFlow<Permission> = MutableSharedFlow(extraBufferCapacity = 64)

    /** Held for the whole of every request, so two prompts never overlap. */
    private val requestMutex: Mutex = Mutex()

    /**
     * Completes when the host has finished with the last dialog a *cancelled* caller left on screen
     * (answered, abandoned or never shown); `null` when no such dialog is up. Cancelling a caller frees
     * [requestMutex] but cannot take the system dialog back, and the host refuses a launch while one is
     * pending, so the next request waits on this before it launches its own. Read and written only with
     * [requestMutex] held, which is the synchronisation (D-21: a plain field behind the mutex).
     */
    private var staleDialog: CompletableDeferred<Unit>? = null

    /**
     * Whether a request already waited the full [staleDialogTimeout] on the current [staleDialog]: the
     * requests after it fail at once instead of waiting again, and the dialog stays recorded until the
     * host is done with it, so no request launches while it is up. Guarded like [staleDialog].
     */
    private var staleDialogGaveUp: Boolean = false

    /** Channel ids already reported as missing, so a status read on every resume warns once. */
    private val reportedMissingChannels: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())

    /** Permissions already reported as undeclared, so a status observed on every resume warns once. */
    private val reportedUndeclared: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())

    /** Flag operations already reported as failed, so a storage that stays down warns once per flag. */
    private val reportedFlagFailures: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())

    /**
     * Flag keys whose removal failed when the permission was granted. Such a flag is stored but no longer
     * true: the permission was granted after it was written. It reads as absent, and a read retries the
     * removal, so a storage that was down for one check cannot turn a later system reset into a permanent
     * denial. A new refusal ([writeFlag]) takes the key out again, since that flag is real. Process memory
     * only: a process that dies before the storage recovers reads the flags until the next granted check
     * clears them.
     */
    private val uncleared: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())

    /** Platform reads already reported as failed (seam name plus Android string), so a read that fails on every resume warns once. */
    private val reportedPlatformFailures: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())

    /**
     * Runs one platform [read]; when it throws, logs once and answers [fallback] instead. The contract is
     * that nothing throws for a platform failure, and each fallback is the reading the module already has
     * for "the platform cannot tell". [CancellationException] is rethrown: it is an `IllegalStateException`
     * and must not be swallowed.
     *
     * `checkSelfPermission` ([isGranted]) is deliberately not guarded: it fails only when the system server
     * is dead, where the process is killed anyway, and no fallback for it is honest (a false "not granted"
     * could produce a false `PermanentlyDenied`).
     */
    private fun <T> platformRead(what: String, fallback: T, read: () -> T): T = try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (cause: Exception) {
        if (reportedPlatformFailures.markReported(what)) logger.w(cause) { "$what threw; read as $fallback" }
        fallback
    }

    /** A raw permission's protection level; `null` (the device does not know it) when the lookup throws. */
    private val protectionOf: (String) -> Protection? = { androidPermission: String ->
        platformRead("protection level of $androidPermission", null) { protectionOf(androidPermission) }
    }

    /** `null` (cannot tell) when the lookup throws. */
    private val shouldShowRationale: (String) -> Boolean? = { androidPermission: String ->
        platformRead("rationale lookup of $androidPermission", null) { shouldShowRationale(androidPermission) }
    }

    /** `false` (not restricted) when the lookup throws. */
    private val isRevokedByPolicy: (String) -> Boolean = { androidPermission: String ->
        platformRead("policy lookup of $androidPermission", false) { isRevokedByPolicy(androidPermission) }
    }

    /** `false` (switched off) when the read throws. */
    private val notificationsEnabled: () -> Boolean = {
        platformRead("notification switch", false) { notificationsEnabled() }
    }

    /** `true` the first time [key] is reported. */
    private fun MutableStateFlow<Set<String>>.markReported(key: String): Boolean =
        key !in getAndUpdate { reported -> if (key in reported) reported else reported + key }

    /** Read, and warned about, on first use — so a status observed on every resume warns once. */
    private val scanDisavowsLocation: Boolean by lazy {
        disavowsLocationForScan().also { disavowed ->
            if (!disavowed) {
                logger.w {
                    "${CommonPermission.BluetoothScan} reads Unavailable: declare " +
                        "android.permission.BLUETOOTH_SCAN in the manifest with " +
                        "android:usesPermissionFlags=\"neverForLocation\""
                }
            }
        }
    }

    override suspend fun check(permission: Permission): PermissionStatus {
        val source: Permission = permission.statusSource()
        return when {
            source is AndroidPermission.SpecialAccess -> specialAccesses.status(source)
            source is AndroidPermission.Role -> roleStatus(source)
            source is AndroidPermission.DeviceAdmin -> deviceAdminStatus(source)
            ruleOf(source) != null -> runtimeStatus(source)
            else -> PermissionStatus.Unavailable
        }
    }

    override suspend fun request(permission: Permission): PermissionStatus =
        requestMutex.withLock { requestOne(permission, CallWaits()) }

    override suspend fun request(permissions: Collection<Permission>): Map<Permission, PermissionStatus> =
        requestMutex.withLock {
            val distinct: List<Permission> = permissions.distinct()
            // One wait of each kind per call, however many permissions settle (see CallWaits).
            val waits: CallWaits = CallWaits()
            // Keyed by status source: two entries that stand for one Android permission on this API
            // level are one request with one answer, never two dialogs.
            val results: MutableMap<Permission, PermissionStatus> = requestSharedDialog(distinct, waits).toMutableMap()
            for (permission in distinct) {
                val source: Permission = permission.statusSource()
                if (source !in results) results[source] = requestOne(permission, waits)
            }
            distinct.associateWith { permission -> results.getValue(permission.statusSource()) }
        }

    /**
     * Re-reads [permission] when collection starts, on every activity resume, and after every request
     * that covered it — or the entry it stands for on this API level. A resume is where a change made in
     * system settings — or by the system itself, auto-resetting an unused app's permissions — becomes
     * visible to the app.
     */
    override fun observe(permission: Permission): Flow<PermissionStatus> {
        val source: Permission = permission.statusSource()
        return callbackFlow {
            // UNDISPATCHED, and before the first tick: the subscription exists before any status read
            // can start on any dispatcher, so a request resolving in between is not emitted to
            // nobody (the flow has no replay).
            launch(start = CoroutineStart.UNDISPATCHED) {
                requestsResolved.collect { resolved -> if (resolved == source) send(Unit) }
            }
            val subscription: ActivitySubscription = addResumedListener { trySend(Unit) }
            trySend(Unit)
            awaitClose { subscription.cancel() }
        }
            .conflate()
            .map { check(source) }
            .distinctUntilChanged()
    }

    override fun openSettings(permission: Permission): Boolean {
        val source: Permission = permission.statusSource()
        val candidates: List<Intent> = when {
            permission is CommonPermission.NotificationChannel -> channelSettings(permission.channelId)
            source == CommonPermission.Notifications -> notificationSettings()

            source is AndroidPermission.SpecialAccess -> specialAccesses.candidates(source)
            source is AndroidPermission.Role -> listOf(resultGrants.defaultAppsSettings(), appDetails())
            source is AndroidPermission.DeviceAdmin -> listOf(resultGrants.securitySettings())
            ruleOf(source) != null -> listOf(appDetails())
            else -> emptyList()
        }
        if (candidates.isEmpty()) {
            logger.d { "No settings screen to open for $permission" }
            return false
        }
        return openScreen(SystemScreenRequest(candidates, context, PermissionScreen(permission)), permission)
    }

    /** The app's notification page, which has the switches of the app and of its channel groups. */
    private fun notificationSettings(): List<Intent> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            add(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
            )
        }
        add(appDetails())
    }

    /**
     * The channel's own page when the channel is what is switched off and the app may post at all.
     * Otherwise the app's notification page: a missing grant is changed there, and a group has no page of
     * its own.
     */
    private fun channelSettings(channelId: String): List<Intent> {
        if (sdkInt < Build.VERSION_CODES.O || !canPostNotifications() || readChannel(channelId) != ChannelState.Off) {
            return notificationSettings()
        }
        val channelPage: Intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, channelId)
        return listOf(channelPage) + notificationSettings()
    }

    /** Whether the notification grant is usable; writes nothing. */
    private fun canPostNotifications(): Boolean =
        notificationsEnabled() &&
            (sdkInt < Build.VERSION_CODES.TIRAMISU || isGranted(Manifest.permission.POST_NOTIFICATIONS))

    /** Read as on when the read throws; a missing channel is logged once. Android 8+ only. */
    private fun readChannel(channelId: String): ChannelState {
        if (sdkInt < Build.VERSION_CODES.O) return ChannelState.On
        val state: ChannelState =
            platformRead("notification channel $channelId", ChannelState.On) { channelState(channelId) }
        if (state == ChannelState.Missing && reportedMissingChannels.markReported(channelId)) {
            logger.w { "Notification channel '$channelId' does not exist yet; it reads as available" }
        }
        return state
    }

    private fun channelAvailability(channelId: String): PermissionAvailability = when (readChannel(channelId)) {
        ChannelState.On, ChannelState.Missing -> PermissionAvailability.Available
        ChannelState.Off -> PermissionAvailability.NotificationChannelDisabled(groupBlocked = false)
        ChannelState.GroupOff -> PermissionAvailability.NotificationChannelDisabled(groupBlocked = true)
    }

    private fun nfc(): PermissionAvailability {
        if (lacks(PackageManager.FEATURE_NFC)) return PermissionAvailability.HardwareAbsent
        // Read as on when the read throws; `null` from a read that worked means there is no adapter.
        return when (platformRead<RadioState?>("NFC switch", RadioState.On) { nfcState() }) {
            null -> PermissionAvailability.HardwareAbsent
            RadioState.Off -> PermissionAvailability.ServiceDisabled(DeviceService.Nfc, canOpenSettings = true)
            RadioState.On -> PermissionAvailability.Available
        }
    }

    override suspend fun availability(permission: Permission): PermissionAvailability = when (permission) {
        is CommonPermission.NotificationChannel -> channelAvailability(permission.channelId)
        CommonPermission.Nfc -> nfc()

        CommonPermission.Location, CommonPermission.LocationBackground ->
            if (lacks(PackageManager.FEATURE_LOCATION)) PermissionAvailability.HardwareAbsent else locationService()

        CommonPermission.Camera -> hardware(PackageManager.FEATURE_CAMERA_ANY)
        CommonPermission.Microphone -> hardware(PackageManager.FEATURE_MICROPHONE)
        CommonPermission.BluetoothConnect -> bluetooth(PackageManager.FEATURE_BLUETOOTH)
        CommonPermission.BluetoothAdvertise -> bluetooth(PackageManager.FEATURE_BLUETOOTH_LE)
        CommonPermission.BluetoothScan -> {
            val radio: PermissionAvailability = bluetooth(PackageManager.FEATURE_BLUETOOTH)
            // Below API 31 a scan delivers nothing while location services are off.
            if (radio == PermissionAvailability.Available && sdkInt < Build.VERSION_CODES.S) locationService() else radio
        }

        // Below API 33 it is location, and from API 28 a Wi-Fi scan returns nothing with the service off.
        AndroidPermission.NearbyWifiDevices ->
            if (sdkInt in Build.VERSION_CODES.P..Build.VERSION_CODES.S_V2) {
                locationService()
            } else {
                PermissionAvailability.Available
            }

        else -> PermissionAvailability.Available
    }

    /** `false` when the lookup throws: nothing then says the hardware is missing. */
    private fun lacks(feature: String): Boolean =
        !platformRead("system feature $feature", true) { hasSystemFeature(feature) }

    private fun hardware(feature: String): PermissionAvailability =
        if (lacks(feature)) PermissionAvailability.HardwareAbsent else PermissionAvailability.Available

    private fun locationService(): PermissionAvailability =
        if (platformRead("location service switch", true) { locationEnabled() }) {
            PermissionAvailability.Available
        } else {
            PermissionAvailability.ServiceDisabled(DeviceService.Location, canOpenSettings = true)
        }

    private fun bluetooth(feature: String): PermissionAvailability {
        if (lacks(feature)) return PermissionAvailability.HardwareAbsent
        // Read as on when the read throws; `null` from a read that worked means there is no adapter.
        return when (platformRead<RadioState?>("Bluetooth switch", RadioState.On) { bluetoothState() }) {
            null -> PermissionAvailability.HardwareAbsent
            RadioState.Off -> PermissionAvailability.ServiceDisabled(DeviceService.Bluetooth, canOpenSettings = true)
            RadioState.On -> PermissionAvailability.Available
        }
    }

    /**
     * A role and a runtime dialog show over the app; a special access and a device admin take the user
     * to a screen, and so do the runtime permissions Android answers in Settings ([opensScreen]).
     * [RequestSurface.None] where the system refuses without showing anything: a background permission
     * without its foreground one, and notifications for an app targeting below API 33.
     */
    override fun requestSurface(permission: Permission, status: PermissionStatus): RequestSurface {
        if (!status.mayShowDialog()) return RequestSurface.None
        return when (val source: Permission = permission.statusSource()) {
            is AndroidPermission.SpecialAccess, is AndroidPermission.DeviceAdmin -> RequestSurface.SystemScreen
            is AndroidPermission.Role -> RequestSurface.SystemDialog
            else -> runtimeSurface(source)
        }
    }

    /**
     * A runtime permission asked in a dialog over the app. "Ask every time" in system settings reads
     * like a permanent denial (no grant, no rationale, a remembered refusal), so only asking tells them
     * apart; a permanent one is answered at once with nothing on screen.
     */
    override fun mayPromptWhenPermanentlyDenied(permission: Permission): Boolean =
        runtimeSurface(permission.statusSource()) == RequestSurface.SystemDialog

    private fun runtimeSurface(source: Permission): RequestSurface {
        val dialog: RuntimeRule.Dialog = ruleOf(source) as? RuntimeRule.Dialog ?: return RequestSurface.None
        val strings: List<String> = dialog.androidPermissions
        // Such an app cannot ask for notifications: the system shows its own prompt, on its own terms.
        if (Manifest.permission.POST_NOTIFICATIONS in strings && targetSdk < Build.VERSION_CODES.TIRAMISU) {
            return RequestSurface.None
        }
        val foreground: Permission? = foregroundOf(source) ?: rawForegroundOf(strings)
        return when {
            foreground != null && !isHeld(foreground) -> RequestSurface.None
            opensScreen(strings) -> RequestSurface.SystemScreen
            else -> RequestSurface.SystemDialog
        }
    }

    /**
     * Whether Android answers a request for [strings] on a Settings screen: any Health Connect
     * permission from API 36; background location from API 30 and background body sensors from
     * API 33, for an app targeting API 30 or higher (an older one gets a dialog linking to Settings).
     */
    private fun opensScreen(strings: List<String>): Boolean {
        if (sdkInt >= Build.VERSION_CODES.BAKLAVA && strings.any { it.startsWith(HEALTH_PERMISSION_PREFIX) }) return true
        if (targetSdk < Build.VERSION_CODES.R) return false
        return (sdkInt >= Build.VERSION_CODES.R && Manifest.permission.ACCESS_BACKGROUND_LOCATION in strings) ||
            (sdkInt >= Build.VERSION_CODES.TIRAMISU && Manifest.permission.BODY_SENSORS_BACKGROUND in strings)
    }

    /**
     * The foreground entry of a background permission asked by its raw name, where the system rejects
     * it without any UI unless that one is granted. A raw health permission has no single foreground
     * entry: any health read permission serves.
     */
    private fun rawForegroundOf(strings: List<String>): Permission? = when {
        sdkInt >= Build.VERSION_CODES.R && Manifest.permission.ACCESS_BACKGROUND_LOCATION in strings ->
            CommonPermission.Location

        sdkInt in Build.VERSION_CODES.TIRAMISU..Build.VERSION_CODES.VANILLA_ICE_CREAM &&
            Manifest.permission.BODY_SENSORS_BACKGROUND in strings -> AndroidPermission.BodySensors

        else -> null
    }

    /** Whether the grants of [permission], a runtime entry, make it usable right now; writes nothing. */
    private fun isHeld(permission: Permission): Boolean {
        val dialog: RuntimeRule.Dialog = ruleOf(permission.statusSource()) as? RuntimeRule.Dialog ?: return true
        return dialog.grantOf(declaredQuietly(dialog.androidPermissions).associateWith(::isGranted)) != Grant.None
    }

    override fun openServiceSettings(service: DeviceService): Boolean {
        val candidates: List<Intent> = when (service) {
            DeviceService.Location -> listOf(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            DeviceService.Bluetooth -> listOf(
                Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE),
                Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
            )

            DeviceService.Nfc -> buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) add(Intent(Settings.Panel.ACTION_NFC))
                add(Intent(Settings.ACTION_NFC_SETTINGS))
            }
        }
        return openScreen(SystemScreenRequest(candidates, context, ServiceSettingsScreen(service)), service)
    }

    // --- requests -------------------------------------------------------------------------------

    /**
     * Tells every [observe] that [source]'s request resolved, and those of every other catalog entry that
     * asks Android for at least one of the strings [source]'s dialog asked for: they are one question to
     * the platform, so a request through one is a reason for the others to re-read. A re-read is side
     * effect free, so the match is an intersection, broader than the containment [coveredBy] needs for
     * its writes. A `Runtime(name)` is not in the catalog and is re-read only at the next resume.
     */
    private fun announceResolved(source: Permission) {
        requestsResolved.tryEmit(source)
        val dialog: RuntimeRule.Dialog = ruleOf(source) as? RuntimeRule.Dialog ?: return
        val strings: List<String> = declaredQuietly(dialog.androidPermissions)
        if (strings.isEmpty()) return
        for (entry: Permission in MIRRORABLE_ENTRIES) {
            val entrySource: Permission = entry.statusSource()
            if (entrySource == source) continue
            val entryRule: RuntimeRule.Dialog = ruleOf(entrySource) as? RuntimeRule.Dialog ?: continue
            if (declaredQuietly(entryRule.androidPermissions).any { it in strings }) requestsResolved.tryEmit(entrySource)
        }
    }

    /** One permission, with [requestMutex] held. */
    private suspend fun requestOne(permission: Permission, waits: CallWaits): PermissionStatus {
        val source: Permission = permission.statusSource()
        val status: PermissionStatus = when {
            source is AndroidPermission.SpecialAccess -> requestSpecialAccess(source, waits)
            source is AndroidPermission.Role -> requestRole(source, waits)
            source is AndroidPermission.DeviceAdmin -> requestDeviceAdmin(source, waits)
            ruleOf(source) != null -> requestRuntime(source, requested = permission, waits = waits)
            else -> PermissionStatus.Unavailable
        }
        announceResolved(source)
        return status
    }

    /**
     * Shows one system dialog for every runtime permission in [permissions] that may still prompt, and
     * returns the status each of those sources reached, keyed by status source; the others are left to
     * [requestOne].
     *
     * Background location is never in the group: Android grants it only on top of foreground location,
     * and ignores a request that asks for both at once.
     */
    private suspend fun requestSharedDialog(
        permissions: List<Permission>,
        waits: CallWaits,
    ): Map<Permission, PermissionStatus> {
        val dialogs: MutableMap<Permission, List<String>> = linkedMapOf()
        val before: MutableMap<Permission, PermissionStatus> = mutableMapOf()
        for (permission in permissions) {
            val source: Permission = permission.statusSource()
            if (foregroundOf(source) != null || source in dialogs) continue
            val dialog: RuntimeRule.Dialog = ruleOf(source) as? RuntimeRule.Dialog ?: continue
            val status: PermissionStatus = runtimeStatus(source)
            if (!status.mayAskRuntime() || source.isScanWithoutDisavowal()) continue
            before[source] = status
            dialogs[source] = declared(source, dialog.androidPermissions)
        }
        if (dialogs.size < 2) return emptyMap()

        val answers: Map<String, Boolean> = launchDialog(dialogs.values.flatten().distinct(), waits)
            ?: return dialogs.mapValues { (source, strings) -> undecided(source, before.getValue(source), strings) }
        return dialogs.mapValues { (source, strings) ->
            settle(source, before.getValue(source), strings, answers.filterKeys { it in strings }, waits)
                .also { announceResolved(source) }
        }
    }

    /** [requested] is only for the log: the entry the caller asked for, when [permission] stands for it. */
    private suspend fun requestRuntime(
        permission: Permission,
        requested: Permission,
        waits: CallWaits,
    ): PermissionStatus {
        val current: PermissionStatus = runtimeStatus(permission)
        if (!current.mayAskRuntime()) {
            logger.d {
                val entry: String = if (requested == permission) "$permission" else "$requested (as $permission)"
                "Not showing a dialog for $entry: already $current"
            }
            return current
        }
        val foreground: Permission? = foregroundOf(permission)
        if (foreground != null && !runtimeStatus(foreground).isUsable) {
            // Android grants a background permission only on top of its foreground one: a request
            // without it is refused without any UI (background location on API 29 would even widen
            // silently into a foreground request). Either way there is no dialog to wait on.
            logger.w { "Not requesting $permission: request $foreground first" }
            return current
        }
        val dialog: RuntimeRule.Dialog = ruleOf(permission) as? RuntimeRule.Dialog ?: return current
        val strings: List<String> = declared(permission, dialog.androidPermissions)
        val answers: Map<String, Boolean> = launchDialog(strings, waits) ?: return current
        return settle(permission, current, strings, answers, waits)
    }

    /**
     * Records and reports the outcome of a dialog that showed [strings] for [permission], which read
     * [before] when it was launched.
     *
     * A refusal of a permission already [PermissionStatus.PermanentlyDenied] records nothing: the system
     * may have answered at once without showing anything, and the refusal that made it permanent is
     * already stored. A dialog the user did see and refuse shows in the rationale, which the status read
     * records.
     *
     * [waits] carries the call's "already waited for an activity" mark: a batch of refused permissions
     * in a backgrounded app waits once, not once per permission.
     */
    private suspend fun settle(
        permission: Permission,
        before: PermissionStatus,
        strings: List<String>,
        answers: Map<String, Boolean>,
        waits: CallWaits,
    ): PermissionStatus {
        // The platform answers an interrupted request with no entries: nothing was decided, so nothing
        // is recorded, and the status is whatever it was.
        if (answers.isEmpty()) return undecided(permission, before, strings)
        val dialog: RuntimeRule.Dialog = ruleOf(permission) as RuntimeRule.Dialog
        return when (dialog.grantOf(answers)) {
            Grant.Full -> {
                clearFlagsGranted(permission, strings, answers)
                PermissionStatus.Granted
            }

            Grant.Limited -> {
                clearFlagsGranted(permission, strings, answers)
                PermissionStatus.Limited
            }

            Grant.None -> if (before == PermissionStatus.PermanentlyDenied) {
                awaitRationaleOnce(strings, waits)
                undecided(permission, before, strings)
            } else {
                // Recorded only now, after the dialog actually resolved. Recording it before launching
                // would turn a dialog that never appeared into a permanent denial the user never made.
                markAsked(permission)
                mirrorAsked(permission, strings, answers)
                // The answer arrives just before the activity is resumed again, and a continuation that
                // runs in that gap finds no activity to ask for the rationale. Waiting for the resume
                // turns "cannot tell" back into an answer in all but a backgrounded app.
                awaitRationaleOnce(strings, waits)
                runtimeStatus(permission)
            }
        }
    }

    /**
     * The status after a request that recorded nothing. From `PermanentlyDenied` with no activity to read
     * the rationale from it stays [before]: nothing was learned, so not the "cannot tell" refusal.
     */
    private suspend fun undecided(permission: Permission, before: PermissionStatus, strings: List<String>): PermissionStatus =
        if (before == PermissionStatus.PermanentlyDenied && rationaleFor(strings) == null) {
            before
        } else {
            runtimeStatus(permission)
        }

    private suspend fun awaitRationaleOnce(strings: List<String>, waits: CallWaits) {
        if (rationaleFor(strings) == null && waits.rationale.compareAndSet(expect = false, update = true)) awaitActivity()
    }

    /**
     * Opens [access]'s screen and suspends until the user is back in the app, then re-reads it.
     *
     * Already granted, or not available: nothing is opened. A screen that could not be opened returns
     * the status unchanged, at once. Behind a cancelled caller's dialog that is still up it waits for
     * that dialog first, like any request, so Settings never opens over it.
     */
    private suspend fun requestSpecialAccess(access: AndroidPermission.SpecialAccess, waits: CallWaits): PermissionStatus {
        val current: PermissionStatus = specialAccesses.status(access)
        if (current !is PermissionStatus.Denied) return current
        val candidates: List<Intent> = specialAccesses.candidates(access)
        if (candidates.isEmpty()) return current
        if (!awaitStaleDialog("The settings screen for $access")) return current
        awaitLaunchableOnce(waits)
        val returned: Boolean = openAndAwaitReturn(SystemScreenRequest(candidates, context, PermissionScreen(access)), access)
        return if (returned) specialAccesses.status(access) else current
    }

    /**
     * Shows the role dialog and waits for its result, then re-reads the role.
     *
     * A result that leaves the role not held is a refusal — the user declined, or backed out — and is
     * remembered: Android itself stops showing the dialog after the second. Nothing is recorded when the
     * dialog could not be shown.
     */
    private suspend fun requestRole(role: AndroidPermission.Role, waits: CallWaits): PermissionStatus {
        val current: PermissionStatus = roleStatus(role)
        if (!current.mayShowDialog()) return current
        val intent: Intent = resultGrants.requestIntent(role) ?: return current
        val resultCode: Int = launchForResult(intent, role, waits) ?: return current
        if (resultCode == INTERRUPTED) {
            logger.d { "The dialog for $role was interrupted; nothing recorded" }
            return roleStatus(role)
        }
        if (resultGrants.isHeld(role) != true) {
            logger.d { "$role was not granted (result $resultCode)" }
            if (readFlag(askedKey(keyPrefix, role)) == null) {
                markAsked(role)
            } else {
                markFlag(rationaleSeenKey(keyPrefix, role))
            }
        }
        return roleStatus(role)
    }

    /**
     * A role is held, or refused once (the asked flag), or refused twice (the rationale flag, reused:
     * for a role it means "Android will not show the dialog again").
     */
    private suspend fun roleStatus(role: AndroidPermission.Role): PermissionStatus = when (resultGrants.isHeld(role)) {
        null -> PermissionStatus.Unavailable
        true -> {
            clearFlags(role)
            PermissionStatus.Granted
        }

        false -> when {
            isSet(rationaleSeenKey(keyPrefix, role)) -> PermissionStatus.PermanentlyDenied
            readFlag(askedKey(keyPrefix, role)) != null -> PermissionStatus.Denied(explainFirst = true)
            else -> PermissionStatus.NotDetermined
        }
    }

    /** Shows the activation screen and waits for its result, then re-reads the admin. */
    private suspend fun requestDeviceAdmin(admin: AndroidPermission.DeviceAdmin, waits: CallWaits): PermissionStatus {
        val current: PermissionStatus = deviceAdminStatus(admin)
        if (current !is PermissionStatus.Denied) return current
        launchForResult(resultGrants.requestIntent(admin), admin, waits) ?: return current
        return deviceAdminStatus(admin)
    }

    /** Android shows the activation screen every time, so a refusal is never permanent. */
    private fun deviceAdminStatus(admin: AndroidPermission.DeviceAdmin): PermissionStatus =
        when (resultGrants.isActive(admin)) {
            null -> PermissionStatus.Unavailable
            true -> PermissionStatus.Granted
            false -> PermissionStatus.Denied(explainFirst = true)
        }

    /** Starts [intent] through the host for a result; the result code, or `null` when nothing was shown. */
    private suspend fun launchForResult(intent: Intent, permission: Permission, waits: CallWaits): Int? =
        launchOnHost("The system screen for $permission", waits) { deliver ->
            // The library's own host can tell an interrupted request from the user backing out; any other
            // host only has a result code, so what it reports as RESULT_CANCELED counts as a refusal.
            val own: ActivityResultPermissionRequestHost? = host as? ActivityResultPermissionRequestHost
            if (own != null) {
                own.launchForResultOrInterrupted(intent) { resultCode -> deliver(resultCode ?: INTERRUPTED) }
            } else {
                host.launchForResult(intent) { resultCode -> deliver(resultCode) }
            }
        }

    /**
     * Opens [request] and suspends until an activity of the app is resumed *after* it opened — the user
     * coming back. `false`, at once, when nothing opened.
     *
     * The resume listener fires synchronously for an activity that is already resumed when it is added;
     * that call is the screen not having appeared yet, and is ignored. Cancelling the caller removes the
     * listener; the screen stays where it is, and the next [check] or [observe] sees what the user did.
     *
     * Any resume after the open ends the wait, so with several windows of the app on screen a window beside
     * Settings that is recreated ends it early. Why not wait for the covered window only: there is no pause
     * signal to tell which window Settings covered, and every heuristic without one can hang instead, which
     * is far worse — this holds [requestMutex], so one stuck request would block every later one.
     */
    private suspend fun openAndAwaitReturn(request: SystemScreenRequest, permission: Permission): Boolean {
        val returned: CompletableDeferred<Boolean> = CompletableDeferred()
        // Handed from the main-thread subscribe to whichever thread finishes the wait; taken once. The cell
        // holds a [ListenerHandle] (identity equality), never the consumer's handle itself: a StateFlow runs
        // `equals` on what it holds, and a handle from a custom ActivityAccess may throw there or be value-based.
        val subscription: MutableStateFlow<ListenerHandle?> = MutableStateFlow(null)
        try {
            // Subscribe and open on the main thread. Off main a listener added while an activity is
            // resumed gets its immediate call posted, not run: it could land after `armed` is set
            // but before the old activity's pause, and end the wait while Settings is on screen.
            // On main that call is synchronous and has been ignored before the screen is opened.
            onMainThread {
                if (!returned.isActive) return@onMainThread
                var armed = false // main thread only: the listener (ActivityAccess contract) and the set below
                subscription.value = ListenerHandle(addResumedListener { if (armed) returned.complete(true) })
                // Finished while subscribing: the finally block may already have taken the (still empty) cell.
                if (!returned.isActive) {
                    subscription.getAndUpdate { null }?.subscription?.cancel()
                    return@onMainThread
                }
                if (openScreen(request, permission)) armed = true else returned.complete(false)
            }
            return returned.await()
        } finally {
            returned.cancel()
            subscription.getAndUpdate { null }?.subscription?.cancel()
        }
    }

    /** Wraps an [ActivitySubscription] so a cell compares it by identity, whatever the consumer's `equals` does. */
    private class ListenerHandle(val subscription: ActivitySubscription)

    /** [what] the screen is for, a permission or a device service, is only for the log. */
    private fun openScreen(request: SystemScreenRequest, what: Any): Boolean {
        val opened: Boolean = try {
            launchScreen(request)
        } catch (cause: Exception) {
            logger.w(cause) { "The system screen launcher threw while opening settings for $what" }
            return false
        }
        if (!opened) logger.w { "Could not open settings for $what" }
        return opened
    }

    private fun appDetails(): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))

    /**
     * Shows the dialog and waits.
     *
     * @return each Android permission's answer, or `null` when the host could not show anything — a
     *   distinction the caller needs, because "no dialog appeared" must not be recorded as a refusal.
     */
    private suspend fun launchDialog(androidPermissions: List<String>, waits: CallWaits): Map<String, Boolean>? =
        launchOnHost("The permission dialog for $androidPermissions", waits) { deliver ->
            host.launch(androidPermissions) { answers -> deliver(answers) }
        }

    /**
     * Runs [launch] on the main thread — an `ActivityResultLauncher` must be started there, and the
     * caller's coroutine may be anywhere — and suspends for the value it delivers.
     *
     * The result is a single-assignment [CompletableDeferred]: the first value to arrive wins and any
     * later one is dropped.
     *
     * @return the delivered value, or `null` when the host could not show anything. A host that both
     *   reports failure and delivers breaks its contract; whichever of the two arrives first is the
     *   result, the other is ignored.
     */
    private suspend fun <T : Any> launchOnHost(what: String, waits: CallWaits, launch: (deliver: (T) -> Unit) -> Boolean): T? {
        if (!awaitStaleDialog(what)) return null
        awaitLaunchableOnce(waits)
        val result: CompletableDeferred<T?> = CompletableDeferred()
        // Completes when the host is done with this launch whatever the caller does: answered, failed
        // to launch, or never launched because the caller was cancelled first.
        val settled: CompletableDeferred<Unit> = CompletableDeferred()
        try {
            onMainThread {
                // Cancelled before this ran (off main it is posted): do not put up a dialog nobody waits for.
                if (!result.isActive) {
                    settled.complete(Unit)
                    return@onMainThread
                }
                val launched: Boolean = runCatching {
                    launch { value ->
                        result.complete(value)
                        settled.complete(Unit)
                    }
                }.getOrElse { cause ->
                    logger.w(cause) { "The permission request host threw while launching" }
                    false
                }
                if (!launched) {
                    settled.complete(Unit)
                    if (result.complete(null)) logger.w { "$what could not be shown" }
                }
            }
            return result.await()
        } finally {
            result.cancel() // a late delivery, or a still-queued launch, now sees a finished request
            // A caller cancelled with its dialog still up: the next request has to wait for that dialog.
            if (!settled.isCompleted) {
                staleDialog = settled
                staleDialogGaveUp = false
            }
        }
    }

    /**
     * Waits until an activity of the app is resumed, at most one bound, before system UI goes on screen;
     * after a wait that timed out, later launches of the same call do not wait again. On a timeout the
     * launch goes on as it always did (a host then reports it could not be shown): the wait adds a bound,
     * never a failure.
     *
     * Why: the answer to a dialog or a system screen is delivered to the paused activity just before it
     * resumes, and a caller on `Dispatchers.Main.immediate` continues inside that delivery; launching there
     * finds no activity, and a Settings screen opened there takes the resume that follows the answer for the
     * user's return.
     */
    private suspend fun awaitLaunchableOnce(waits: CallWaits) {
        if (waits.launchTimedOut.value) return
        if (!awaitLaunchable()) waits.launchTimedOut.value = true
    }

    /**
     * Waits, for at most [staleDialogTimeout], until the dialog an earlier cancelled caller left on
     * screen is resolved, so a request queued behind it gets its own dialog instead of a refused launch.
     * Cancelling the waiting caller ends the wait at once.
     *
     * @return `false` when the dialog was still up at the timeout: the request then fails like a refused
     *   launch (nothing shown, status unchanged). The wait is not repeated: while that dialog is still up,
     *   later requests fail at once, so the host never sees a launch with a dialog pending.
     */
    private suspend fun awaitStaleDialog(what: String): Boolean {
        val stale: CompletableDeferred<Unit> = staleDialog ?: return true
        if (stale.isCompleted) {
            staleDialog = null
            return true
        }
        val resolved: Unit? = if (staleDialogGaveUp) null else withTimeoutOrNull(staleDialogTimeout) { stale.await() }
        if (resolved == null) {
            staleDialogGaveUp = true
            logger.w { "$what could not be shown: an earlier cancelled request's dialog is still on screen" }
            return false
        }
        staleDialog = null
        return true
    }

    private fun onMainThread(block: () -> Unit) {
        val main: Looper = Looper.getMainLooper()
        if (Looper.myLooper() == main) block() else Handler(main).post(block)
    }

    // --- status ---------------------------------------------------------------------------------

    /**
     * The entry whose status, dialog and remembered refusals [this] is on this API level: itself, except
     * where the rule says it is another entry (Bluetooth scanning below API 31, background location
     * below API 29).
     */
    private fun Permission.statusSource(): Permission =
        when (val rule: RuntimeRule? = ruleOf(this)) {
            is RuntimeRule.SameAs -> rule.permission.statusSource()
            else -> this
        }

    /**
     * `BLUETOOTH_SCAN` declared without `neverForLocation`: Android would withhold scan results without
     * fine location, which this entry never asks for, so a grant could not make scanning work.
     */
    private fun Permission.isScanWithoutDisavowal(): Boolean =
        this == CommonPermission.BluetoothScan && !scanDisavowsLocation

    private fun ruleOf(permission: Permission): RuntimeRule? = runtimeRule(permission, sdkInt, targetSdk, protectionOf)

    /** Whether a request from this status may put a dialog on screen. */
    private fun PermissionStatus.mayShowDialog(): Boolean =
        this is PermissionStatus.NotDetermined || this is PermissionStatus.Denied || this is PermissionStatus.Limited

    /**
     * Whether a runtime request from this status is worth launching: also from `PermanentlyDenied`,
     * which "Ask every time" reads as. Only for the status of a [RuntimeRule.Dialog]; the notification
     * switch reads `PermanentlyDenied` too and has no dialog to launch.
     */
    private fun PermissionStatus.mayAskRuntime(): Boolean =
        mayShowDialog() || this is PermissionStatus.PermanentlyDenied

    /** The strings of [androidPermissions] the manifest declares, without reporting; all of them when it cannot be read. */
    private fun declaredQuietly(androidPermissions: List<String>): List<String> {
        val declared: Set<String> = declaredPermissions() ?: return androidPermissions
        return androidPermissions.filter { it in declared }
    }

    /** The strings of [androidPermissions] the manifest declares; all of them when it cannot be read. */
    private fun declared(permission: Permission, androidPermissions: List<String>): List<String> {
        val present: List<String> = declaredQuietly(androidPermissions)
        if (present.isEmpty() && declaredPermissions() != null && reportedUndeclared.markReported(permission.id)) {
            logger.w { "$permission reads Unavailable: declare ${androidPermissions.joinToString(" or ")} in the manifest" }
        }
        return present
    }

    private suspend fun runtimeStatus(permission: Permission): PermissionStatus =
        when (val rule: RuntimeRule? = ruleOf(permission)) {
            null -> PermissionStatus.Unavailable
            RuntimeRule.NoGrantNeeded -> PermissionStatus.Granted
            is RuntimeRule.SameAs -> runtimeStatus(rule.permission)
            // Not a permission, and nothing but settings changes it.
            RuntimeRule.NotificationSwitch ->
                if (notificationsEnabled()) PermissionStatus.Granted else PermissionStatus.PermanentlyDenied

            // Nothing to ask, nothing to remember: the app holds it or cannot get it from any prompt.
            is RuntimeRule.StatusOnly ->
                if (isGranted(rule.androidPermission)) {
                    PermissionStatus.Granted
                } else {
                    // NFC is the manifest's to declare: say so once.
                    if (permission == CommonPermission.Nfc) declared(permission, listOf(rule.androidPermission))
                    PermissionStatus.Unavailable
                }

            is RuntimeRule.Dialog -> dialogStatus(permission, rule)
        }

    private suspend fun dialogStatus(permission: Permission, rule: RuntimeRule.Dialog): PermissionStatus {
        if (permission.isScanWithoutDisavowal()) return PermissionStatus.Unavailable
        val androidPermissions: List<String> = declared(permission, rule.androidPermissions)
        if (androidPermissions.isEmpty()) return PermissionStatus.Unavailable

        val grants: Map<String, Boolean> = androidPermissions.associateWith(::isGranted)
        when (rule.grantOf(grants)) {
            Grant.Full -> {
                clearFlagsGranted(permission, androidPermissions, grants)
                return PermissionStatus.Granted
            }

            Grant.Limited -> {
                clearFlagsGranted(permission, androidPermissions, grants)
                return PermissionStatus.Limited
            }

            Grant.None -> Unit
        }
        if (androidPermissions.any(isRevokedByPolicy)) return PermissionStatus.Restricted

        val askedValue: String? = readFlag(askedKey(keyPrefix, permission))
        val asked: Boolean = askedValue != null
        return when (rationaleFor(androidPermissions)) {
            true -> {
                markFlag(rationaleSeenKey(keyPrefix, permission))
                mirrorRationaleSeen(permission, androidPermissions)
                PermissionStatus.Denied(explainFirst = true)
            }

            false -> when {
                !asked -> PermissionStatus.NotDetermined
                isSet(rationaleSeenKey(keyPrefix, permission)) -> PermissionStatus.PermanentlyDenied
                // Written by a version that never recorded refusals: read it as that version did.
                askedValue == LEGACY_ASKED -> PermissionStatus.PermanentlyDenied
                // Asked, never refused: the dialog was dismissed, and the system will show it again.
                else -> PermissionStatus.NotDetermined
            }

            null -> if (asked) PermissionStatus.Denied(explainFirst = false) else PermissionStatus.NotDetermined
        }
    }

    /**
     * The other catalog entries that ask Android for nothing but strings [strings] already holds (and for
     * at least one the manifest declares), with the declared strings each asks for. Several entries can
     * stand for one Android permission without being the same entry (`PhotoLibrary` and `AudioLibrary`
     * below API 33, `Calendar` and `CalendarWriteOnly`); the platform's "will not show again" is per
     * string, so what is learned through one is learned for these too. Entries that stand for another
     * (`SameAs`) already share flags and are left out; so is anything the catalog does not list (a
     * `Runtime(name)` keeps its own flags). Reads nothing and reports nothing.
     */
    private fun coveredBy(permission: Permission, strings: List<String>): List<Pair<Permission, List<String>>> =
        MIRRORABLE_ENTRIES.mapNotNull { entry: Permission ->
            if (entry == permission || entry.statusSource() != entry) return@mapNotNull null
            val rule: RuntimeRule.Dialog = ruleOf(entry) as? RuntimeRule.Dialog ?: return@mapNotNull null
            val entryStrings: List<String> = declaredQuietly(rule.androidPermissions)
            if (entryStrings.isEmpty() || !strings.containsAll(entryStrings)) return@mapNotNull null
            // Last, because it reads the manifest: an entry that shares no string is never asked.
            if (entry.isScanWithoutDisavowal()) return@mapNotNull null
            entry to entryStrings
        }

    /** After a refusal of [permission] through [strings]: the same refusal, as the other entries read it. */
    private suspend fun mirrorAsked(permission: Permission, strings: List<String>, answers: Map<String, Boolean>) {
        for ((entry: Permission, entryStrings: List<String>) in coveredBy(permission, strings)) {
            val rule: RuntimeRule.Dialog = ruleOf(entry) as RuntimeRule.Dialog
            if (rule.grantOf(answers.filterKeys { it in entryStrings }) == Grant.None) markAsked(entry)
        }
    }

    /**
     * [permission] is granted (or limited) through [strings]: clears its flags and those of every entry
     * [coveredBy] shares them with whose own grant over [grants] holds, the mirror of [mirrorAsked]. An
     * entry that is not granted keeps its flags, so a write-only grant never clears the full calendar.
     */
    private suspend fun clearFlagsGranted(permission: Permission, strings: List<String>, grants: Map<String, Boolean>) {
        clearFlags(permission)
        for ((entry: Permission, entryStrings: List<String>) in coveredBy(permission, strings)) {
            val rule: RuntimeRule.Dialog = ruleOf(entry) as RuntimeRule.Dialog
            if (rule.grantOf(grants.filterKeys { it in entryStrings }) != Grant.None) clearFlags(entry)
        }
    }

    /** After the platform asked for a rationale for [permission]'s [strings]: the other entries that ask for the same also saw it. */
    private suspend fun mirrorRationaleSeen(permission: Permission, strings: List<String>) {
        for ((entry: Permission, entryStrings: List<String>) in coveredBy(permission, strings)) {
            if (rationaleFor(entryStrings) == true) markFlag(rationaleSeenKey(keyPrefix, entry))
        }
    }

    private fun isGranted(androidPermission: String): Boolean =
        context.checkSelfPermission(androidPermission) == PackageManager.PERMISSION_GRANTED

    /**
     * The rationale answer for a group: `true` if the platform wants any of it explained, `null` when
     * there is no activity to ask.
     */
    private fun rationaleFor(androidPermissions: List<String>): Boolean? {
        var answer: Boolean = false
        for (androidPermission in androidPermissions) {
            when (shouldShowRationale(androidPermission)) {
                null -> return null
                true -> answer = true
                false -> Unit
            }
        }
        return answer
    }

    // --- flags ----------------------------------------------------------------------------------

    private suspend fun isSet(key: String): Boolean = readFlag(key) == FLAG_SET

    /**
     * The flag under [key], `null` when it is absent or the storage could not read it. An unreadable
     * flag reads as absent (the safe side: nothing is turned into a permanent denial), and is reported
     * to the logger once per key, so a storage that is down says so without a line on every check.
     */
    private suspend fun readFlag(key: String): String? {
        if (key in uncleared.value) {
            // Stale since the permission was granted: retry its removal, and read as absent either way.
            removeFlag(key)
            return null
        }
        return readStoredFlag(key)
    }

    private suspend fun readStoredFlag(key: String): String? =
        when (val result: StorageResult<String?> = storage.get(key)) {
            is StorageResult.Success -> result.value
            is StorageResult.Failure -> {
                reportFlagFailure("read", key, result)
                null
            }
        }

    private suspend fun writeFlag(key: String, value: String) {
        uncleared.update { it - key }
        val result: StorageResult<Unit> = storage.put(key, value)
        if (result is StorageResult.Failure) reportFlagFailure("write", key, result)
    }

    private suspend fun removeFlag(key: String) {
        when (val result: StorageResult<Unit> = storage.remove(key)) {
            is StorageResult.Success -> uncleared.update { it - key }
            is StorageResult.Failure -> {
                uncleared.update { it + key }
                reportFlagFailure("remove", key, result)
            }
        }
    }

    /** Warns the first time [operation] on [key] fails; a storage that stays down does not fill the log. */
    private fun reportFlagFailure(operation: String, key: String, failure: StorageResult.Failure) {
        if (reportedFlagFailures.markReported("$operation $key")) {
            logger.w { "Could not $operation the permission flag $key (${failure.error}); it is treated as not set" }
        }
    }

    /** Records that the dialog was shown, leaving a flag an earlier version wrote as it is. */
    private suspend fun markAsked(permission: Permission) {
        val key: String = askedKey(keyPrefix, permission)
        if (readFlag(key) == null) writeFlag(key, ASKED)
    }

    /**
     * Sets a flag, but only when it is not set already — which keeps a repeated [check] of a
     * permission that keeps asking for a rationale from writing on every call.
     */
    private suspend fun markFlag(key: String) {
        if (!isSet(key)) writeFlag(key, FLAG_SET)
    }

    /**
     * Removes both flags, but only those there are to remove. A flag the storage cannot read is removed
     * anyway (a write only on that failure, so [check] stays a query in the common case), and one that
     * cannot be removed is remembered in [uncleared].
     *
     * The guard is what keeps [check] a query. It runs on every check of a granted permission — the
     * overwhelmingly common call — and the overwhelmingly common state there is "granted, nothing
     * stored", where an unconditional `remove` would turn each check into a persistent write.
     */
    private suspend fun clearFlags(permission: Permission) {
        listOf(askedKey(keyPrefix, permission), rationaleSeenKey(keyPrefix, permission)).forEach { key: String ->
            val present: Boolean = key in uncleared.value || when (val result: StorageResult<String?> = storage.get(key)) {
                is StorageResult.Success -> result.value != null
                is StorageResult.Failure -> {
                    reportFlagFailure("read", key, result)
                    true
                }
            }
            if (present) removeFlag(key)
        }
    }
}
