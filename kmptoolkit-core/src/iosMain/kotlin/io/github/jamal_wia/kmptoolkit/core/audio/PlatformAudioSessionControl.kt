@file:OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class, BetaInteropApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.cValue
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryOptionAllowBluetooth
import platform.AVFAudio.AVAudioSessionCategoryOptionAllowBluetoothA2DP
import platform.AVFAudio.AVAudioSessionCategoryOptionDefaultToSpeaker
import platform.AVFAudio.AVAudioSessionCategoryOptionDuckOthers
import platform.AVFAudio.AVAudioSessionCategoryOptionMixWithOthers
import platform.AVFAudio.AVAudioSessionCategoryPlayAndRecord
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionModeDefault
import platform.AVFAudio.AVAudioSessionModeMeasurement
import platform.AVFAudio.AVAudioSessionModeMoviePlayback
import platform.AVFAudio.AVAudioSessionModeVoiceChat
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation
import platform.AVFAudio.IOBufferDuration
import platform.AVFAudio.availableInputs
import platform.AVFAudio.preferredIOBufferDuration
import platform.AVFAudio.setPreferredIOBufferDuration
import platform.AVFAudio.setActive
import platform.Foundation.NSBundle
import platform.Foundation.NSError
import platform.Foundation.NSOperatingSystemVersion
import platform.Foundation.NSProcessInfo
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationState

/**
 * `AVAudioSessionCategoryOptionBluetoothHighQualityRecording`, as the value of the SDK header: it exists
 * from iOS 26, so it is only set there.
 */
private const val BLUETOOTH_HIGH_QUALITY_RECORDING: ULong = 0x80000uL

private const val HIGH_QUALITY_RECORDING_MAJOR_VERSION: Long = 26L

private const val QUIET_ALERTS_MAJOR_VERSION: Long = 14L
private const val QUIET_ALERTS_MINOR_VERSION: Long = 5L

/**
 * What to put back once the suite's wish for a short IO cycle ends. With no preference set, the system reports 0,
 * and asking for 0 would ask for the shortest cycle there is, so the cycle it actually ran is put back.
 */
internal fun ioBufferToRestore(preferred: Double, actual: Double): Double? =
    preferred.takeIf { it > 0.0 } ?: actual.takeIf { it > 0.0 }

/**
 * Whether the application is in the background. Main thread. False where there is no application to ask: an app
 * extension, which may not even name it, or a bare test process.
 */
internal fun isApplicationInBackground(): Boolean {
    if (NSBundle.mainBundle.bundlePath.endsWith(".appex")) return false
    return runCatching { UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateBackground }
        .getOrDefault(false)
}

/** The category-option bits of [this]; [highQualityAvailable] says whether the system knows the iOS 26 bit. */
internal fun AudioSessionOptions.toCategoryOptionBits(highQualityAvailable: Boolean): ULong {
    var bits: ULong = 0uL
    if (bluetoothHfp) bits = bits or AVAudioSessionCategoryOptionAllowBluetooth
    if (bluetoothA2dp) bits = bits or AVAudioSessionCategoryOptionAllowBluetoothA2DP
    if (bluetoothHighQualityRecording && highQualityAvailable) bits = bits or BLUETOOTH_HIGH_QUALITY_RECORDING
    if (defaultToSpeaker) bits = bits or AVAudioSessionCategoryOptionDefaultToSpeaker
    if (mixWithOthers) bits = bits or AVAudioSessionCategoryOptionMixWithOthers
    if (duckOthers) bits = bits or AVAudioSessionCategoryOptionDuckOthers
    return bits
}

/** The real `AVAudioSession.sharedInstance()`. Every `NSError` is captured and thrown. */
internal object PlatformAudioSessionControl : AudioSessionControl {

    private val session: AVAudioSession get() = AVAudioSession.sharedInstance()

    override fun snapshot(): SessionSnapshot =
        SessionSnapshot(category = session.category, mode = session.mode, options = session.categoryOptions)

    override fun configure(category: AudioSessionCategory, mode: AudioSessionMode, options: AudioSessionOptions) {
        val highQuality: Boolean = NSProcessInfo.processInfo.isOperatingSystemAtLeastVersion(highQualityVersion())
        setCategory(
            category = when (category) {
                AudioSessionCategory.PLAY_AND_RECORD -> AVAudioSessionCategoryPlayAndRecord
                AudioSessionCategory.PLAYBACK -> AVAudioSessionCategoryPlayback
            },
            mode = when (mode) {
                AudioSessionMode.DEFAULT -> AVAudioSessionModeDefault
                AudioSessionMode.MEASUREMENT -> AVAudioSessionModeMeasurement
                AudioSessionMode.VOICE_CHAT -> AVAudioSessionModeVoiceChat
                AudioSessionMode.MOVIE_PLAYBACK -> AVAudioSessionModeMoviePlayback
            },
            options = options.toCategoryOptionBits(highQuality),
        )
    }

    override fun activate() {
        refusing(AudioSessionRefusedException.Stage.ACTIVATE, "activated") { errorRef ->
            session.setActive(true, error = errorRef.ptr)
        }
    }

    override fun deactivateQuietly() {
        session.setActive(active = false, error = null)
    }

    override fun deactivate() {
        // NotifyOthersOnDeactivation: without it another app's music stays paused until it notices.
        session.setActive(
            active = false,
            withOptions = AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation,
            error = null,
        )
    }

    override fun restore(snapshot: SessionSnapshot) {
        setCategory(
            category = snapshot.category ?: return,
            mode = snapshot.mode ?: AVAudioSessionModeDefault,
            options = snapshot.options,
        )
    }

    override fun setPreferredInput(port: String?) {
        val description: AVAudioSessionPortDescription? = port?.let { uid: String ->
            session.availableInputs.orEmpty()
                .filterIsInstance<AVAudioSessionPortDescription>()
                .firstOrNull { it.UID == uid }
                ?: throw AudioSessionRefusedException(
                    stage = AudioSessionRefusedException.Stage.PREFERRED_INPUT,
                    errorDomain = null,
                    errorCode = null,
                    message = "The audio input '$uid' is not among the available inputs.",
                )
        }
        refusing(AudioSessionRefusedException.Stage.PREFERRED_INPUT, "given the preferred input") { errorRef ->
            session.setPreferredInput(description, error = errorRef.ptr)
        }
    }

    /** What the app had asked for before the suite's first wish. Only the coordinator calls, under its lock. */
    private var ioBufferBefore: Double? = null

    override fun setPreferredIoBufferDuration(seconds: Double?) {
        if (seconds != null) {
            if (ioBufferBefore == null) {
                ioBufferBefore = ioBufferToRestore(session.preferredIOBufferDuration, session.IOBufferDuration)
            }
            session.setPreferredIOBufferDuration(seconds, error = null)
        } else {
            val before: Double = ioBufferBefore ?: return
            ioBufferBefore = null
            session.setPreferredIOBufferDuration(before, error = null)
        }
    }

    override fun prefersNoSystemAlertInterruptions(): Boolean =
        hasQuietAlerts() && session.prefersNoInterruptionsFromSystemAlerts

    override fun setPrefersNoSystemAlertInterruptions(prefers: Boolean) {
        if (hasQuietAlerts()) session.setPrefersNoInterruptionsFromSystemAlerts(prefers, error = null)
    }

    private fun hasQuietAlerts(): Boolean = NSProcessInfo.processInfo.isOperatingSystemAtLeastVersion(
        cValue<NSOperatingSystemVersion> {
            majorVersion = QUIET_ALERTS_MAJOR_VERSION
            minorVersion = QUIET_ALERTS_MINOR_VERSION
            patchVersion = 0
        },
    )

    private fun setCategory(category: String?, mode: String?, options: ULong) {
        refusing(AudioSessionRefusedException.Stage.SET_CATEGORY, "configured") { errorRef ->
            session.setCategory(category = category, mode = mode, options = options, error = errorRef.ptr)
        }
    }

    private fun highQualityVersion(): CValue<NSOperatingSystemVersion> = cValue {
        majorVersion = HIGH_QUALITY_RECORDING_MAJOR_VERSION
        minorVersion = 0
        patchVersion = 0
    }

    private inline fun refusing(
        stage: AudioSessionRefusedException.Stage,
        verb: String,
        call: (ObjCObjectVar<NSError?>) -> Boolean,
    ) {
        memScoped {
            val errorRef: ObjCObjectVar<NSError?> = alloc()
            val done: Boolean = call(errorRef)
            val error: NSError? = errorRef.value
            if (!done || error != null) {
                throw AudioSessionRefusedException(
                    stage = stage,
                    errorDomain = error?.domain,
                    errorCode = error?.code,
                    message = "AVAudioSession could not be $verb: ${error?.localizedDescription}",
                )
            }
        }
    }
}
