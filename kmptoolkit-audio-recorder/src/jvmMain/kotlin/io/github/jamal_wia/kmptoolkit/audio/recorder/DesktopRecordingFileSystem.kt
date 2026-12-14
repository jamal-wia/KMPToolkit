package io.github.jamal_wia.kmptoolkit.audio.recorder

import java.io.File

/**
 * The desktop file system. A desktop app has no private directory of its own, so the default is the user's data
 * directory of the operating system and, under it, the name of the program the JVM was started with. Both are only
 * defaults: [RecordingStorage.directoryPath] and [RecordingStorage.directoryName] replace them.
 *
 * @param property reads a system property; [environment] an environment variable. Parameters for tests.
 */
internal class DesktopRecordingFileSystem(
    private val property: (String) -> String? = System::getProperty,
    private val environment: (String) -> String? = System::getenv,
) : RecordingFileSystem {

    override fun appPrivateDirectory(): String {
        val os: String = property("os.name").orEmpty().lowercase()
        val home = File(property("user.home").orEmpty())
        val directory: File = when {
            os.startsWith("mac") -> File(home, "Library/Application Support")
            // Local, not roaming: hours of audio must not be copied to a server at every logoff.
            os.startsWith("windows") -> environment("LOCALAPPDATA")?.takeIf { File(it).isAbsolute }?.let(::File)
                ?: File(home, "AppData/Local")
            // The XDG rule: a relative value is ignored.
            else -> environment("XDG_DATA_HOME")?.takeIf { File(it).isAbsolute }?.let(::File)
                ?: File(home, ".local/share")
        }
        return directory.path
    }

    // A packaged application has the path of its launcher in `jpackage.app-path`; `sun.java.command` is the main class or
    // the jar, followed by the program's arguments.
    override fun applicationIdentifier(): String {
        val launcher: String = property("jpackage.app-path").orEmpty()
            .substringAfterLast('/').substringAfterLast('\\').removeSuffix(".exe")
        val program: String = property("sun.java.command").orEmpty()
        val jar: Int = program.indexOf(".jar")
        val name: String = if (launcher.isNotEmpty()) {
            launcher
        } else if (jar >= 0) {
            program.substring(0, jar).substringAfterLast('/').substringAfterLast('\\')
        } else {
            program.substringBefore(' ').substringAfterLast('/')
        }
        val safe: String = name.map { if (it.isLetterOrDigit() || it in "._- ") it else '_' }.joinToString("").trim()
        return if (safe.isEmpty() || safe.all { it == '.' }) FALLBACK_NAME else safe
    }

    override fun resolve(directory: String, name: String): String = File(directory, name).path

    override fun parentOf(path: String): String? = File(path).parent

    override fun isAbsolute(path: String): Boolean = File(path).isAbsolute

    override fun ensureWritableDirectory(path: String): Boolean = safely(false) {
        val directory = File(path)
        directory.mkdirs()
        directory.isDirectory && directory.canWrite()
    }

    // `usableSpace` answers 0 also when it cannot tell, so a missing path is reported as unknown.
    override fun freeSpaceBytes(path: String): Long = safely(-1L) {
        val file = File(path)
        if (file.exists()) file.usableSpace else -1L
    }

    override fun exists(path: String): Boolean = safely(false) { File(path).exists() }

    override fun isRegularFile(path: String): Boolean = safely(true) { File(path).isFile }

    override fun delete(path: String) {
        safely(false) { File(path).delete() }
    }

    private inline fun <T> safely(otherwise: T, action: () -> T): T = try {
        action()
    } catch (_: SecurityException) {
        otherwise
    }

    private companion object {
        const val FALLBACK_NAME: String = "recordings"
    }
}
