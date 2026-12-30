package io.github.jamal_wia.kmptoolkit.permission

import io.github.jamal_wia.kmptoolkit.logging.Logger
import io.github.jamal_wia.kmptoolkit.logging.NoopLogger
import io.github.jamal_wia.kmptoolkit.logging.w
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.CoreBluetooth.CBManagerAuthorizationAllowedAlways
import platform.CoreBluetooth.CBManagerStatePoweredOff
import platform.CoreBluetooth.CBManagerStateUnsupported
import platform.CoreLocation.CLAuthorizationStatus
import platform.CoreLocation.kCLAuthorizationStatusNotDetermined
import platform.Foundation.NSError
import platform.Photos.PHAccessLevelAddOnly
import platform.Photos.PHAccessLevelReadWrite
import platform.UIKit.UIApplicationOpenNotificationSettingsURLString
import platform.UIKit.UIApplicationOpenSettingsURLString
import platform.UserNotifications.UNAuthorizationStatus

private const val NFC_UNREADABLE: String = "NFC reading availability"
private const val ALARM_AUTHORIZATION_MISSING: String = "alarm authorization missing"
private const val ALARM_AUTHORIZATION_UNREADABLE: String = "alarm authorization unreadable"

/**
 * Creates the iOS [PermissionController].
 *
 * It takes nothing but [options] and a logger, which is the whole reason the factory is per-platform
 * rather than an `expect fun`: iOS needs no context, no activity, and no storage. Every authorization it reads is
 * a value the OS itself keeps and reports, with "not determined" among the values, so there is nothing
 * for this library to remember — compare `AndroidPermissionConfig`.
 *
 * Two iOS facts shape everything here, and both are in
 * `docs/kmptoolkit-permission/05-platform-notes.md`:
 *
 * - **A refusal is final.** iOS shows its system dialog at most once per install. Anything the
 *   user declines therefore reports [PermissionStatus.PermanentlyDenied], and only the one-time
 *   "always" location upgrade reads [PermissionStatus.Denied]. Explain *before* calling
 *   [PermissionController.request], while the status is still [PermissionStatus.NotDetermined].
 * - **Every permission you request needs an `Info.plist` purpose string.** iOS terminates an app that
 *   requests one without it. This controller checks first: a permission whose key is missing reads
 *   [PermissionStatus.Unavailable], a request shows nothing, and the missing key is logged.
 *
 * It answers for every [CommonPermission] and every [IosPermission]; any other type is
 * [PermissionStatus.Unavailable].
 *
 * [PermissionController.availability] reports Location Services switched off, a missing camera or motion
 * coprocessor, and - only once Bluetooth is authorized, so that reading it never prompts - Bluetooth
 * switched off or absent, and a device without an NFC reader for [CommonPermission.Nfc]. A
 * [CommonPermission.NotificationChannel] is [CommonPermission.Notifications] in every respect: iOS has no
 * per-category switch. The microphone is always available: every iPhone and iPad has one built in, and
 * whether the audio route has an input right now is not a lasting fact about the hardware.
 *
 * @param options how notifications are asked for, the purpose key of the temporary full accuracy upgrade, and the
 *   AlarmKit calls behind [IosPermission.Alarms].
 * @param logger where a rejected authorization request or a missing purpose string is reported.
 * @throws IllegalStateException when `options.temporaryFullAccuracyPurposeKey` is set and is not a key of the
 *   app's `NSLocationTemporaryUsageDescriptionDictionary`: reported here, not at request time, so that
 *   [PermissionController.request] never throws.
 */
public fun createPermissionController(
    options: IosPermissionOptions = IosPermissionOptions(),
    logger: Logger = NoopLogger,
): PermissionController = IosPermissionController(logger, options, hasUsageDescription = ::hasInfoPlistKey)

/**
 * iOS's [PermissionController].
 *
 * @param hasUsageDescription whether the app's `Info.plist` has a key — a seam, so the "missing purpose
 *   string" path is testable in a test bundle that has none.
 * @param port every platform call the controller makes — a seam, so the controller's own logic is testable
 *   against a scripted fake; the real platform by default.
 * @param hasAlarmKit whether this OS has AlarmKit (iOS 26+) — a seam, so the older-OS answer is testable.
 */
internal class IosPermissionController(
    private val logger: Logger,
    private val options: IosPermissionOptions,
    private val hasUsageDescription: (String) -> Boolean,
    private val port: IosAuthorizationPort = SystemIosAuthorizations,
    private val hasAlarmKit: Boolean = isIosAtLeast(26),
) : PermissionController {

    init {
        // Reported here, when the controller is created, so that `request` keeps its promise that nothing
        // throws: a purpose key the bundle lacks terminates the app at the prompt, and the bundle cannot
        // change while the app runs.
        options.temporaryFullAccuracyPurposeKey?.let { key: String -> requireTemporaryPurposeKey(port, key) }
    }

    /** A permission whose request just resolved, so every [observe] of it re-reads at once. */
    private val requestsResolved: MutableSharedFlow<Permission> = MutableSharedFlow(extraBufferCapacity = 64)

    /** Held for the whole of every request, so two prompts never overlap. */
    private val requestMutex: Mutex = Mutex()

    /** Purpose strings already reported missing, so a status observed on every activation warns once. */
    private val reportedMissing: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())

    override suspend fun check(permission: Permission): PermissionStatus {
        val permission: Permission = permission.unaliased()
        // Before the purpose string: below iOS 26 there is nothing for the app to configure.
        if (permission == IosPermission.Alarms && !hasAlarmKit) return PermissionStatus.Unavailable
        val missing: String = missingUsageDescription(permission) ?: return PermissionStatus.Unavailable
        if (missing.isNotEmpty()) return PermissionStatus.Unavailable
        return currentStatus(permission)
    }

    override suspend fun request(permission: Permission): PermissionStatus =
        requestMutex.withLock { requestOne(permission) }

    override suspend fun request(permissions: Collection<Permission>): Map<Permission, PermissionStatus> =
        requestMutex.withLock {
            val asked: List<Permission> = permissions.distinct()
            // iOS has no shared dialog: one prompt after another, each waiting for the previous one.
            asked.forEach { permission: Permission -> requestOne(permission) }
            // Every answer is read after the last prompt, never kept from the moment its own request ended: a
            // later entry can change an earlier one (the temporary full accuracy of Location lifts the
            // LocationBackground that was answered Limited before it). A read shows no UI.
            asked.associateWith { permission: Permission -> check(permission) }
        }

    override fun observe(permission: Permission): Flow<PermissionStatus> =
        callbackFlow {
            // UNDISPATCHED, and before the first tick: subscribed before any status read can start on
            // any dispatcher (the flow has no replay).
            launch(start = CoroutineStart.UNDISPATCHED) {
                requestsResolved.collect { resolved -> if (resolved.statusSource() == permission.statusSource()) send(Unit) }
            }
            val unregister: () -> Unit = port.addBecameActiveListener { trySend(Unit) }
            trySend(Unit)
            awaitClose { unregister() }
        }
            .conflate()
            .map { check(permission) }
            .distinctUntilChanged()

    override suspend fun availability(permission: Permission): PermissionAvailability = when (permission) {
        CommonPermission.Nfc -> nfcAvailability()
        CommonPermission.Location, CommonPermission.LocationBackground ->
            if (port.locationServicesEnabled()) {
                PermissionAvailability.Available
            } else {
                // While the services are off iOS reports "denied" (or leaves the status undetermined), so
                // this read is what tells "off" apart from a refusal.
                PermissionAvailability.ServiceDisabled(
                    DeviceService.Location,
                    canOpenSettings = true,
                    readsAsRefusal = true,
                )
            }
        CommonPermission.Camera -> availableIf(port.hasVideoCaptureDevice())
        CommonPermission.BluetoothConnect, CommonPermission.BluetoothScan, CommonPermission.BluetoothAdvertise ->
            bluetoothAvailability(permission)
        CommonPermission.MotionActivity -> availableIf(port.isMotionActivityAvailable())
        else -> PermissionAvailability.Available
    }

    /** iOS has no NFC switch: the only thing to read is whether the device has a reader. */
    private fun nfcAvailability(): PermissionAvailability {
        val reading: Boolean? = port.isNfcReadingAvailable()
        if (reading == null && markReported(NFC_UNREADABLE)) {
            logger.w { "Could not read whether this device reads NFC tags; read as available" }
        }
        return availableIf(reading != false)
    }

    private fun availableIf(hardwarePresent: Boolean): PermissionAvailability =
        if (hardwarePresent) PermissionAvailability.Available else PermissionAvailability.HardwareAbsent

    /** Reading the radio takes a `CBCentralManager`, and creating one before authorization raises the prompt. */
    private suspend fun bluetoothAvailability(permission: Permission): PermissionAvailability {
        if (missingUsageDescription(permission) != "" ||
            port.bluetoothAuthorization() != CBManagerAuthorizationAllowedAlways
        ) {
            return PermissionAvailability.Available
        }
        return when (port.bluetoothPowerState()) {
            // iOS has no screen an app may open to switch Bluetooth on.
            CBManagerStatePoweredOff ->
                PermissionAvailability.ServiceDisabled(DeviceService.Bluetooth, canOpenSettings = false)
            CBManagerStateUnsupported -> PermissionAvailability.HardwareAbsent
            else -> PermissionAvailability.Available
        }
    }

    /**
     * The missing purpose string is not looked at: [check] already reads such a permission
     * [PermissionStatus.Unavailable], from which nothing shows.
     */
    override fun requestSurface(permission: Permission, status: PermissionStatus): RequestSurface {
        val permission: Permission = permission.unaliased()
        if (usageDescriptionKeys(permission) == null || !asksFrom(permission, status)) return RequestSurface.None
        val nothingToUpgrade: Boolean = permission == CommonPermission.Notifications &&
            notificationOptionsToAsk(upgrading = status == PermissionStatus.Limited).isEmpty()
        return if (nothingToUpgrade) RequestSurface.None else RequestSurface.SystemDialog
    }

    /**
     * Whether a request for [permission] from [status] goes to iOS at all. From any other status iOS shows
     * nothing, so asking would suspend on a callback that fires at once with the same answer - or, for a
     * missing purpose string, terminate the app.
     */
    private fun asksFrom(permission: Permission, status: PermissionStatus): Boolean = when {
        // Motion activity is asked by querying it, and there is nothing to answer without the hardware.
        permission == CommonPermission.MotionActivity && !port.isMotionActivityAvailable() -> false
        // There is no NFC prompt: the reader session is what the user sees, and it asks nothing.
        permission == CommonPermission.Nfc -> false
        status == PermissionStatus.NotDetermined || status is PermissionStatus.Denied -> true
        else -> status == PermissionStatus.Limited && permission.upgradesFromLimited()
    }

    /** iOS has a public link to the app's own page only; there is none to the Bluetooth switch. */
    override fun openServiceSettings(service: DeviceService): Boolean = when (service) {
        DeviceService.Location -> openSettingsPage(UIApplicationOpenSettingsURLString)
        // No NFC switch exists, so no ServiceDisabled(Nfc) is ever reported here.
        DeviceService.Bluetooth, DeviceService.Nfc -> false
    }

    override fun openSettings(permission: Permission): Boolean {
        val permission: Permission = permission.unaliased()
        if (missingUsageDescription(permission) == null) return false
        // The notification page itself, where this OS has a URL for it (iOS 15.4+); the app's page
        // otherwise, which has a Notifications row.
        val urlString: String =
            if (permission == CommonPermission.Notifications && isIosAtLeast(15, 4)) {
                UIApplicationOpenNotificationSettingsURLString
            } else {
                UIApplicationOpenSettingsURLString
            }
        return openSettingsPage(urlString)
    }

    private fun openSettingsPage(urlString: String): Boolean {
        val opened: Boolean = port.openSettingsUrl(urlString)
        if (!opened) logger.w { "The system settings URL cannot be opened on this device" }
        return opened
    }

    /**
     * The entry whose request answers [this] too: iOS has one Bluetooth authorization for every
     * Bluetooth entry, and one events authorization for both calendar entries.
     */
    private fun Permission.statusSource(): Permission = when (this) {
        is CommonPermission.NotificationChannel -> CommonPermission.Notifications
        CommonPermission.BluetoothScan, CommonPermission.BluetoothAdvertise -> CommonPermission.BluetoothConnect
        CommonPermission.CalendarWriteOnly -> CommonPermission.Calendar
        else -> this
    }

    /**
     * A notification channel is the notification permission in everything but [availability]: iOS has no
     * per-category switch. Unlike [statusSource] this stands for the whole entry, keys and dialog included.
     */
    private fun Permission.unaliased(): Permission =
        if (this is CommonPermission.NotificationChannel) CommonPermission.Notifications else this

    /**
     * The `Info.plist` key [permission] needs and the app lacks: `""` when nothing is missing, `null`
     * when this controller does not know [permission] at all. A missing key is logged.
     */
    private fun missingUsageDescription(permission: Permission): String? {
        val keys: List<String> = usageDescriptionKeys(permission) ?: return null
        val missing: String = keys.firstOrNull { key -> !hasUsageDescription(key) } ?: return ""
        if (markReported(missing)) logger.w { "$permission reads Unavailable: add $missing to Info.plist" }
        return missing
    }

    /** Adds [key] to [reportedMissing]; `true` when it was not there yet. */
    private fun markReported(key: String): Boolean =
        key !in reportedMissing.getAndUpdate { reported -> if (key in reported) reported else reported + key }

    /** The purpose strings a request for [permission] needs; `null` for a type this controller does not know. */
    private fun usageDescriptionKeys(permission: Permission): List<String>? = when (permission) {
        CommonPermission.Notifications, is CommonPermission.NotificationChannel -> emptyList()
        CommonPermission.Microphone -> listOf("NSMicrophoneUsageDescription")
        CommonPermission.Camera -> listOf("NSCameraUsageDescription")
        CommonPermission.Location -> listOf("NSLocationWhenInUseUsageDescription")
        CommonPermission.LocationBackground ->
            listOf("NSLocationWhenInUseUsageDescription", "NSLocationAlwaysAndWhenInUseUsageDescription")
        CommonPermission.AudioLibrary -> listOf("NSAppleMusicUsageDescription")
        CommonPermission.BluetoothConnect, CommonPermission.BluetoothScan, CommonPermission.BluetoothAdvertise ->
            listOf("NSBluetoothAlwaysUsageDescription")
        CommonPermission.PhotoLibrary -> listOf("NSPhotoLibraryUsageDescription")
        CommonPermission.PhotoLibraryAdd -> listOf("NSPhotoLibraryAddUsageDescription")
        CommonPermission.Contacts -> listOf("NSContactsUsageDescription")
        // iOS 17 split the calendar purpose string by access level; the old key is ignored there.
        CommonPermission.Calendar ->
            listOf(if (isIosAtLeast(17)) "NSCalendarsFullAccessUsageDescription" else "NSCalendarsUsageDescription")
        CommonPermission.CalendarWriteOnly ->
            listOf(if (isIosAtLeast(17)) "NSCalendarsWriteOnlyAccessUsageDescription" else "NSCalendarsUsageDescription")
        CommonPermission.MotionActivity -> listOf("NSMotionUsageDescription")
        CommonPermission.Nfc -> listOf("NFCReaderUsageDescription")
        IosPermission.Tracking -> listOf("NSUserTrackingUsageDescription")
        IosPermission.SpeechRecognition -> listOf("NSSpeechRecognitionUsageDescription")
        IosPermission.Reminders ->
            listOf(if (isIosAtLeast(17)) "NSRemindersFullAccessUsageDescription" else "NSRemindersUsageDescription")
        IosPermission.FocusStatus -> listOf("NSFocusStatusUsageDescription")
        IosPermission.Alarms -> listOf(ALARM_USAGE_DESCRIPTION_KEY)
        else -> null
    }

    private suspend fun currentStatus(permission: Permission): PermissionStatus = when (permission) {
        CommonPermission.Notifications -> checkNotifications()
        CommonPermission.Microphone -> recordPermissionStatus(port.recordPermission())
        CommonPermission.Camera -> captureStatus(port.cameraAuthorization())
        CommonPermission.Location ->
            foregroundLocationStatus(port.locationAuthorization(), port.isLocationAccuracyReduced())
        CommonPermission.LocationBackground -> backgroundLocationStatus(
            port.locationAuthorization(),
            port.alwaysUpgradeAsked,
            port.isLocationAccuracyReduced(),
        )
        CommonPermission.AudioLibrary -> mediaLibraryStatus(port.mediaLibraryAuthorization())
        CommonPermission.BluetoothConnect, CommonPermission.BluetoothScan, CommonPermission.BluetoothAdvertise ->
            bluetoothStatus(port.bluetoothAuthorization())
        CommonPermission.PhotoLibrary -> photoLibraryStatus(port.photoLibraryAuthorization(PHAccessLevelReadWrite))
        CommonPermission.PhotoLibraryAdd -> photoLibraryStatus(port.photoLibraryAuthorization(PHAccessLevelAddOnly))
        CommonPermission.Contacts -> contactsStatus(port.contactsAuthorization())
        CommonPermission.Calendar -> calendarStatus(port.calendarAuthorization(), writeOnly = false)
        CommonPermission.CalendarWriteOnly -> calendarStatus(port.calendarAuthorization(), writeOnly = true)
        CommonPermission.MotionActivity -> motionActivityStatus(port.motionAuthorization())
        // No authorization exists: the purpose string, checked by the caller, is all an app needs.
        CommonPermission.Nfc -> PermissionStatus.Granted
        IosPermission.Tracking -> trackingStatus(port.trackingAuthorization())
        IosPermission.SpeechRecognition -> speechRecognitionStatus(port.speechRecognitionAuthorization())
        IosPermission.Reminders -> remindersStatus(port.remindersAuthorization())
        IosPermission.FocusStatus -> focusStatusStatus(port.focusStatusAuthorization())
        IosPermission.Alarms -> checkAlarms()
        else -> PermissionStatus.Unavailable
    }

    /** One permission, with [requestMutex] held. */
    private suspend fun requestOne(permission: Permission): PermissionStatus =
        requestDialog(permission).also { requestsResolved.tryEmit(permission.statusSource()) }

    private suspend fun requestDialog(requested: Permission): PermissionStatus {
        val permission: Permission = requested.unaliased()
        val current: PermissionStatus = check(permission)
        if (!asksFrom(permission, current)) return current
        return when (permission) {
            CommonPermission.Notifications -> requestNotifications(upgrading = current is PermissionStatus.Limited)
            CommonPermission.Microphone -> requestMicrophone()
            CommonPermission.Camera -> requestCamera()
            CommonPermission.Location -> {
                if (current is PermissionStatus.Limited) {
                    // upgradesFromLimited() lets Limited through only when the key is configured.
                    options.temporaryFullAccuracyPurposeKey?.let { key: String -> port.requestTemporaryFullAccuracy(key) }
                } else {
                    port.requestWhenInUse()
                }
                currentStatus(permission)
            }
            CommonPermission.LocationBackground -> requestBackgroundLocation()
            CommonPermission.AudioLibrary -> mediaLibraryStatus(port.requestMediaLibrary())
            CommonPermission.BluetoothConnect, CommonPermission.BluetoothScan, CommonPermission.BluetoothAdvertise ->
                bluetoothStatus(port.requestBluetooth())
            CommonPermission.PhotoLibrary ->
                photoLibraryStatus(port.requestPhotoLibrary(PHAccessLevelReadWrite))
            CommonPermission.PhotoLibraryAdd ->
                photoLibraryStatus(port.requestPhotoLibrary(PHAccessLevelAddOnly))
            CommonPermission.Contacts -> {
                port.requestContacts { error -> logger.w { "Contacts authorization failed: $error" } }
                // Re-read rather than trusting the Boolean: it does not tell limited from full.
                currentStatus(permission)
            }
            CommonPermission.Calendar, CommonPermission.CalendarWriteOnly -> {
                port.requestCalendar(writeOnly = permission == CommonPermission.CalendarWriteOnly) { error ->
                    logger.w { "Calendar authorization failed: $error" }
                }
                currentStatus(permission)
            }
            CommonPermission.MotionActivity -> {
                port.requestMotionActivity()
                currentStatus(permission)
            }
            IosPermission.Tracking -> trackingStatus(port.requestTracking())
            IosPermission.SpeechRecognition -> speechRecognitionStatus(port.requestSpeechRecognition())
            IosPermission.Reminders -> {
                port.requestReminders { error -> logger.w { "Reminders authorization failed: $error" } }
                currentStatus(permission)
            }
            IosPermission.FocusStatus -> focusStatusStatus(port.requestFocusStatus())
            IosPermission.Alarms -> requestAlarms()
            else -> current
        }
    }

    /**
     * Whether iOS still shows a dialog from a [PermissionStatus.Limited] grant of this entry: the full
     * notification prompt from provisional, the full-access prompt from write-only calendar access, and
     * temporary full accuracy from approximate location when [IosPermissionOptions.temporaryFullAccuracyPurposeKey]
     * is set. A limited photo library or contact list is changed in the system's own pickers instead.
     */
    private fun Permission.upgradesFromLimited(): Boolean =
        this == CommonPermission.Notifications || this == CommonPermission.Calendar ||
            (this == CommonPermission.Location && options.temporaryFullAccuracyPurposeKey != null)

    /**
     * iOS grants "always" as an upgrade of "when in use": asking for it while location is not
     * determined shows the "when in use" dialog first, and the upgrade is offered later by the system.
     * Asking again from "when in use" shows the upgrade prompt — at most once per install.
     */
    private suspend fun requestBackgroundLocation(): PermissionStatus {
        if (port.locationAuthorization() == kCLAuthorizationStatusNotDetermined) {
            port.requestWhenInUse()
            return backgroundLocationStatus(port.locationAuthorization(), reducedAccuracy = port.isLocationAccuracyReduced())
        }
        val status: CLAuthorizationStatus = port.requestAlways()
        return backgroundLocationStatus(status, port.alwaysUpgradeAsked, port.isLocationAccuracyReduced())
    }

    /** The app's AlarmKit read; [PermissionStatus.Unavailable], logged once, when it is missing or throws. */
    private suspend fun checkAlarms(): PermissionStatus {
        val authorization: IosAlarmAuthorization? = options.alarmAuthorization
        if (authorization == null) {
            if (markReported(ALARM_AUTHORIZATION_MISSING)) {
                logger.w { "Alarms reads Unavailable: set IosPermissionOptions.alarmAuthorization" }
            }
            return PermissionStatus.Unavailable
        }
        return try {
            alarmStatus(authorization.status())
        } catch (error: Exception) {
            // A CancellationException of the adapter's own (a timeout inside it, say) is a failure like any
            // other; only the caller's cancellation is passed on.
            currentCoroutineContext().ensureActive()
            if (markReported(ALARM_AUTHORIZATION_UNREADABLE)) {
                logger.w { "Reading the alarm authorization failed: $error" }
            }
            PermissionStatus.Unavailable
        }
    }

    /** A failed request is logged and answered with what the authorization reads afterwards. */
    private suspend fun requestAlarms(): PermissionStatus {
        val authorization: IosAlarmAuthorization = options.alarmAuthorization ?: return checkAlarms()
        return try {
            alarmStatus(authorization.request())
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            logger.w { "Alarm authorization failed: $error" }
            checkAlarms()
        }
    }

    /** The one common authorization iOS answers only asynchronously. */
    private suspend fun checkNotifications(): PermissionStatus =
        suspendCancellableCoroutine { continuation ->
            port.notificationAuthorization { authorization: UNAuthorizationStatus? ->
                val status: PermissionStatus = notificationStatus(authorization)
                if (continuation.isActive) continuation.resume(status)
            }
        }

    /** Empty when there is nothing more to ask for: provisional alone, already provisional. */
    private fun notificationOptionsToAsk(upgrading: Boolean): Set<IosNotificationOption> =
        if (upgrading) options.notificationOptions - IosNotificationOption.Provisional else options.notificationOptions

    /**
     * Asks with [options]' notification options — without provisional when [upgrading] from a
     * provisional grant, since asking for provisional again would show nothing.
     */
    private suspend fun requestNotifications(upgrading: Boolean): PermissionStatus {
        val asked: Set<IosNotificationOption> = notificationOptionsToAsk(upgrading)
        if (asked.isEmpty()) return checkNotifications()
        suspendCancellableCoroutine { continuation ->
            port.requestNotifications(authorizationOptions(asked)) { error: NSError? ->
                if (error != null) logger.w { "Notification authorization failed: $error" }
                if (continuation.isActive) continuation.resume(Unit)
            }
        }
        // Re-read rather than trusting the Boolean: it does not tell provisional from full.
        return checkNotifications()
    }

    private suspend fun requestMicrophone(): PermissionStatus =
        suspendCancellableCoroutine { continuation ->
            port.requestRecordPermission { granted: Boolean ->
                if (continuation.isActive) continuation.resume(granted.toStatus())
            }
        }

    private suspend fun requestCamera(): PermissionStatus =
        suspendCancellableCoroutine { continuation ->
            port.requestCameraAccess { granted: Boolean ->
                if (continuation.isActive) continuation.resume(granted.toStatus())
            }
        }

    /**
     * A refused iOS request is permanent, not a "denied once" — the dialog it came from will not
     * appear a second time.
     */
    private fun Boolean.toStatus(): PermissionStatus =
        if (this) PermissionStatus.Granted else PermissionStatus.PermanentlyDenied
}
