@file:OptIn(ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionDataSourceDescription
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.maximumInputNumberOfChannels
import platform.AVFAudio.preferredInputNumberOfChannels
import platform.AVFAudio.preferredInputOrientation
import platform.AVFAudio.setPreferredInputNumberOfChannels
import platform.AVFAudio.setPreferredInputOrientation

/** The session and port preferences a stereo request changes. */
internal interface StereoPreferences {
    val polarPattern: String?
    val dataSource: Any?
    val orientation: Long

    /** False when the system refuses the pattern. */
    fun setPolarPattern(pattern: String?): Boolean

    fun setDataSource(source: Any?)

    fun setOrientation(orientation: Long)
}

/** One stereo request that can be taken back: none of its preferences may outlive the recording. */
internal class StereoChange(private val preferences: StereoPreferences) {

    private val polarPattern: String? = preferences.polarPattern
    private val dataSource: Any? = preferences.dataSource
    private val orientation: Long = preferences.orientation

    /** False, with nothing changed, when the system refuses the stereo pattern. */
    fun apply(stereoPattern: String?, source: Any?, portrait: Long): Boolean {
        if (!preferences.setPolarPattern(stereoPattern)) return false
        preferences.setDataSource(source)
        preferences.setOrientation(portrait)
        return true
    }

    fun undo() {
        preferences.setOrientation(orientation)
        preferences.setDataSource(dataSource)
        preferences.setPolarPattern(polarPattern)
    }
}

/** The session's preference of how many input channels to record. */
internal interface ChannelPreferences {
    /** 0 when nothing was asked for. */
    val preferredChannels: Long

    /** What the route of now can give; 0 when it has no input. */
    val maximumChannels: Long

    fun setChannels(channels: Long)
}

/**
 * The channel count the recording asks for, on every route, so that none inherits an earlier recording's value,
 * and what to put back afterwards.
 */
internal class ChannelChange(private val preferences: ChannelPreferences) {

    private val before: Long = preferences.preferredChannels

    /** [beyondMaximum] where the route's maximum does not tell yet, as right after asking for stereo. */
    fun prefer(requested: Int, beyondMaximum: Boolean) {
        val maximum: Long = preferences.maximumChannels
        val wanted: Long = requested.toLong()
        preferences.setChannels(if (beyondMaximum || maximum <= 0) wanted else minOf(wanted, maximum))
    }

    fun undo() {
        // "No preference" cannot be asked back: the route's maximum is the closest to it, never a forced mono.
        val restored: Long = if (before > 0) before else preferences.maximumChannels
        if (restored > 0) preferences.setChannels(restored)
    }
}

internal class SessionStereoPreferences(
    private val session: AVAudioSession,
    private val port: AVAudioSessionPortDescription,
    private val source: AVAudioSessionDataSourceDescription,
) : StereoPreferences {
    override val polarPattern: String? get() = source.preferredPolarPattern
    override val dataSource: Any? get() = port.preferredDataSource
    override val orientation: Long get() = session.preferredInputOrientation

    override fun setPolarPattern(pattern: String?): Boolean = source.setPreferredPolarPattern(pattern, error = null)

    override fun setDataSource(source: Any?) {
        port.setPreferredDataSource(source as AVAudioSessionDataSourceDescription?, error = null)
    }

    override fun setOrientation(orientation: Long) {
        session.setPreferredInputOrientation(orientation, error = null)
    }
}

internal class SessionChannelPreferences(private val session: AVAudioSession) : ChannelPreferences {
    override val preferredChannels: Long get() = session.preferredInputNumberOfChannels
    override val maximumChannels: Long get() = session.maximumInputNumberOfChannels

    override fun setChannels(channels: Long) {
        session.setPreferredInputNumberOfChannels(channels, error = null)
    }
}
