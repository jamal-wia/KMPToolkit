@file:OptIn(ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionDataSourceDescription
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.preferredInputNumberOfChannels
import platform.AVFAudio.preferredInputOrientation
import platform.AVFAudio.setPreferredInputNumberOfChannels
import platform.AVFAudio.setPreferredInputOrientation

/** The session and port preferences a stereo request changes. */
internal interface StereoPreferences {
    val polarPattern: String?
    val dataSource: Any?
    val orientation: Long
    val channels: Long

    /** False when the system refuses the pattern. */
    fun setPolarPattern(pattern: String?): Boolean

    fun setDataSource(source: Any?)

    fun setOrientation(orientation: Long)

    fun setChannels(channels: Long)
}

/** One stereo request that can be taken back: none of its preferences may outlive the recording. */
internal class StereoChange(private val preferences: StereoPreferences) {

    private val polarPattern: String? = preferences.polarPattern
    private val dataSource: Any? = preferences.dataSource
    private val orientation: Long = preferences.orientation
    private val channels: Long = preferences.channels

    /** False, with nothing changed, when the system refuses the stereo pattern. */
    fun apply(stereoPattern: String?, source: Any?, portrait: Long): Boolean {
        if (!preferences.setPolarPattern(stereoPattern)) return false
        preferences.setDataSource(source)
        preferences.setOrientation(portrait)
        preferences.setChannels(STEREO_CHANNELS)
        return true
    }

    fun undo() {
        // With no preference the system reports 0 channels, which it does not take back; one is its default.
        preferences.setChannels(channels.coerceAtLeast(1))
        preferences.setOrientation(orientation)
        preferences.setDataSource(dataSource)
        preferences.setPolarPattern(polarPattern)
    }
}

private const val STEREO_CHANNELS: Long = 2

internal class SessionStereoPreferences(
    private val session: AVAudioSession,
    private val port: AVAudioSessionPortDescription,
    private val source: AVAudioSessionDataSourceDescription,
) : StereoPreferences {
    override val polarPattern: String? get() = source.preferredPolarPattern
    override val dataSource: Any? get() = port.preferredDataSource
    override val orientation: Long get() = session.preferredInputOrientation
    override val channels: Long get() = session.preferredInputNumberOfChannels

    override fun setPolarPattern(pattern: String?): Boolean = source.setPreferredPolarPattern(pattern, error = null)

    override fun setDataSource(source: Any?) {
        port.setPreferredDataSource(source as AVAudioSessionDataSourceDescription?, error = null)
    }

    override fun setOrientation(orientation: Long) {
        session.setPreferredInputOrientation(orientation, error = null)
    }

    override fun setChannels(channels: Long) {
        session.setPreferredInputNumberOfChannels(channels, error = null)
    }
}
