package io.github.jamal_wia.kmptoolkit.core.audio.ffm.linux

private const val FALLBACK_NAME: String = "java"

/**
 * The name of the running program: the file of [launcher], the `jpackage.app-path` property a packaged application has,
 * else the jar or the main class of [command], the `sun.java.command` property, which is followed by the program
 * arguments.
 */
internal fun programName(
    command: String = System.getProperty("sun.java.command").orEmpty(),
    launcher: String? = System.getProperty("jpackage.app-path"),
): String {
    launcher?.substringAfterLast('/')?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val jar: Int = command.indexOf(".jar")
    val name: String = if (jar >= 0) {
        command.substring(0, jar).substringAfterLast('/')
    } else {
        command.substringBefore(' ').substringAfterLast('/')
    }
    return name.trim().ifEmpty { FALLBACK_NAME }
}
