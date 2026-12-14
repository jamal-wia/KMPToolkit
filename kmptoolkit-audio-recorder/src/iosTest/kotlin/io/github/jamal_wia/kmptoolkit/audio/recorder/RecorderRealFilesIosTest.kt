package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.createFileAccess
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID

internal class RecorderRealFilesIosTest : RecorderRealFilesTests() {
    override val files: FileAccess = createFileAccess()

    @OptIn(ExperimentalForeignApi::class)
    override fun newRoot(): String {
        val path = "${NSTemporaryDirectory().trimEnd('/')}/recorder-${NSUUID().UUIDString}"
        NSFileManager.defaultManager.createDirectoryAtPath(path, true, null, null)
        return path
    }

    @OptIn(ExperimentalForeignApi::class)
    override fun deleteTree(path: String) {
        NSFileManager.defaultManager.removeItemAtPath(path, null)
    }
}
