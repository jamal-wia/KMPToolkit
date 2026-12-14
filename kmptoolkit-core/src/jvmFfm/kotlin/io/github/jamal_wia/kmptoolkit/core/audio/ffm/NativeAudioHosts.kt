package io.github.jamal_wia.kmptoolkit.core.audio.ffm

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioHost
import io.github.jamal_wia.kmptoolkit.core.audio.NativeAudioHostProvider
import java.util.Locale

/**
 * The native [DesktopAudioHost] per operating system, on `java.lang.foreign`. Loaded by class name on JDK 22+ only.
 * No operating system has a binding yet: each answers `null`, so the Java Sound host serves.
 */
internal class NativeAudioHosts : NativeAudioHostProvider {
    override fun create(osName: String): DesktopAudioHost? {
        val name: String = osName.lowercase(Locale.ROOT)
        return when {
            name.startsWith("mac") || name.contains("darwin") -> null
            name.startsWith("windows") -> null
            name.startsWith("linux") -> null
            else -> null
        }
    }
}
