package io.github.jamal_wia.kmptoolkit.audio.recorder

import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * The filesystem operations [DefaultAudioRecorder] needs, isolated so its checks can be tested
 * without touching a real disk and so no `java.io` / `NSFileManager` type leaks into common code.
 */
internal interface RecordingFileSystem {

    /**
     * The app-private base directory recordings go under when
     * [RecordingStorage.directoryPath] is not set: `Context.getFilesDir()` on Android, the app's
     * `Documents` directory on iOS.
     */
    fun appPrivateDirectory(): String

    /**
     * The consumer's own application id / bundle identifier, used as the default subdirectory name
     * so the library hardcodes no identifier of its own.
     */
    fun applicationIdentifier(): String

    /** Joins [directory] and [name] with the platform separator. */
    fun resolve(directory: String, name: String): String

    /** The directory part of [path], or `null` if it has none. */
    fun parentOf(path: String): String?

    /**
     * Whether [path] is absolute for this file system. The default is the POSIX rule (`/…`), which
     * is the only one on iOS and on a device; the Android implementation defers to the running JVM
     * so a Windows host (where host tests of the module run) accepts `C:\…`.
     */
    // path-hygiene-ignore: PH5 the documented default is the POSIX rule (iOS, a device); the Android implementation overrides it with the JVM's own
    fun isAbsolute(path: String): Boolean = path.startsWith('/')

    /**
     * Creates [path] and any missing parents, then reports whether the result is a directory that
     * can be written to. Returns `false` rather than throwing for an ordinary permission problem.
     */
    fun ensureWritableDirectory(path: String): Boolean

    /** Free bytes on the volume holding [path], or `-1` if the platform could not report it. */
    fun freeSpaceBytes(path: String): Long

    /** Whether a file or directory exists at [path]. Never throws; `false` when unsure. */
    fun exists(path: String): Boolean

    /**
     * Whether [path] is an existing regular file, as opposed to missing or a directory. Never throws.
     * The recorder asks it after the encoder finished, to refuse to call a recording that is no longer
     * there complete. An implementation that cannot tell answers `true`, so the default does.
     */
    fun isRegularFile(path: String): Boolean = true

    /** Deletes [path] if it exists. Never throws; a failure to delete is not worth a crash. */
    fun delete(path: String)
}

/**
 * Wall-clock milliseconds since the Unix epoch, used only to make a generated file name sortable.
 * Not what makes it unique — see [FileNameToken]. Injected so a test can pin the name a recording
 * gets.
 */
internal fun interface EpochClock {
    fun nowMillis(): Long
}

/**
 * The part of a generated file name that makes it unique. The timestamp alone does not: two
 * recorders sharing a directory (the default) can prepare in the same millisecond, and the wall
 * clock can step backwards; either way two recordings would get one path, the second would
 * overwrite the first, and a failed preparation of the second would delete the first's file.
 *
 * [Random] — 128 random bits — is what the factories use. Injected only so the module's own tests
 * can pin the name a recording gets.
 */
@OptIn(ExperimentalUuidApi::class)
internal fun interface FileNameToken {
    fun next(): String

    companion object {
        /** A random UUID in hex: unique without coordination between recorders or processes. */
        val Random: FileNameToken = FileNameToken { Uuid.random().toHexString() }
    }
}
