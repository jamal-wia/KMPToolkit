package io.github.jamal_wia.kmptoolkit.core.audio

import java.io.File

/** Where `jpackage` puts the runtime inside a macOS application. */
private const val PACKAGED_RUNTIME: String = "/Contents/runtime/Contents/Home"

/**
 * Whether [javaHome] is the runtime of a packaged macOS application whose `Info.plist` names no
 * `NSMicrophoneUsageDescription`, so that opening an input would end the process. `false` whenever that cannot be told:
 * a runtime that is not packaged this way, a list that cannot be read or is binary.
 */
internal fun isPackagedWithoutMicrophoneDescription(javaHome: String): Boolean {
    if (!javaHome.endsWith(PACKAGED_RUNTIME)) return false
    val application: String = javaHome.removeSuffix(PACKAGED_RUNTIME)
    if (!application.endsWith(".app")) return false
    val list: String = runCatching { File(application, "Contents/Info.plist").readText() }.getOrNull() ?: return false
    return !list.startsWith("bplist") && "<key>NSMicrophoneUsageDescription</key>" !in list
}
