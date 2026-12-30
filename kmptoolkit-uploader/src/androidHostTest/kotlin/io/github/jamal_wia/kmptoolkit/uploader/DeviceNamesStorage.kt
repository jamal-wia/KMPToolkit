package io.github.jamal_wia.kmptoolkit.uploader

import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.FileMetadata
import io.github.jamal_wia.kmptoolkit.files.FileNames
import io.github.jamal_wia.kmptoolkit.files.FileResult
import io.github.jamal_wia.kmptoolkit.files.WriteOptions
import io.github.jamal_wia.kmptoolkit.files.createFileAccess
import io.github.jamal_wia.kmptoolkit.testsupport.PathSyntax
import io.github.jamal_wia.kmptoolkit.testsupport.TestHost
import java.io.File

/**
 * The journal storage of a device, on any host. A device takes every item id that has no '/' as a file name; a
 * Windows host does not (`:`, `*`, `CON`, a trailing dot), so there the entry names are escaped on their way to the disk
 * and read back, which leaves the storage above the file system exactly as it runs on a device.
 */
internal fun deviceOutcomeStorage(dir: File, leftoversDir: File): AndroidOutcomeStorage =
    AndroidOutcomeStorage(dir, leftoversDir, files = deviceNames(createFileAccess()))

private fun deviceNames(real: FileAccess): FileAccess {
    if (TestHost.pathSyntax == PathSyntax.POSIX) return real
    return object : FileAccess by real {
        override fun writeAtomically(path: String, bytes: ByteArray, options: WriteOptions): FileResult<Unit> =
            real.writeAtomically(escaped(path), bytes, options)

        override fun readBytes(path: String, maxBytes: Long): FileResult<ByteArray> = real.readBytes(escaped(path), maxBytes)

        override fun delete(path: String): FileResult<Unit> = real.delete(escaped(path))

        override fun metadata(path: String, followLinks: Boolean): FileMetadata? = real.metadata(escaped(path), followLinks)

        override fun list(path: String): FileResult<List<String>> = when (val listed = real.list(path)) {
            is FileResult.Success -> FileResult.Success(listed.value.map(::unescaped).sorted())
            is FileResult.Failure -> listed
        }
    }
}

/** [path] with its last segment spelled so that Windows takes it. */
private fun escaped(path: String): String {
    val file = File(path)
    val name: String = file.name
    var spelled: String = name.map { if (it in "<>:\"|?*%\\" || it < ' ') escape(it) else it.toString() }.joinToString("")
    if (spelled.endsWith('.') || spelled.endsWith(' ')) spelled = spelled.dropLast(1) + escape(spelled.last())
    if (FileNames.isWindowsReserved(spelled)) spelled = escape(spelled.first()) + spelled.drop(1)
    return File(file.parentFile, spelled).path
}

private fun escape(c: Char): String = "%" + c.code.toString(16).padStart(4, '0')

private fun unescaped(name: String): String =
    Regex("%([0-9a-f]{4})").replace(name) { it.groupValues[1].toInt(16).toChar().toString() }
