package io.github.jamal_wia.kmptoolkit.core.audio.ffm

import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioHost
import io.github.jamal_wia.kmptoolkit.core.audio.NativeAudioHostProvider
import io.github.jamal_wia.kmptoolkit.core.audio.ffm.linux.linuxAudioHost
import io.github.jamal_wia.kmptoolkit.core.audio.ffm.mac.macAudioHost
import io.github.jamal_wia.kmptoolkit.core.audio.ffm.win.windowsAudioHost
import java.util.Locale

/**
 * The native [DesktopAudioHost] per operating system, on `java.lang.foreign`. Loaded by class name on JDK 22+ only.
 * An operating system without a binding answers `null`, so the Java Sound host serves.
 */
internal class NativeAudioHosts : NativeAudioHostProvider {
    override fun create(osName: String): DesktopAudioHost? {
        val name: String = osName.lowercase(Locale.ROOT)
        return when {
            name.startsWith("mac") || name.contains("darwin") -> macAudioHost()
            name.startsWith("windows") -> windowsAudioHost()
            name.startsWith("linux") -> linuxAudioHost()
            else -> null
        }
    }
}
