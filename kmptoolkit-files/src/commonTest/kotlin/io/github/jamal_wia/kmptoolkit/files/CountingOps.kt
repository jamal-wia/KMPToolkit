@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.files

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.spi.FileSystemOps
import io.github.jamal_wia.kmptoolkit.files.spi.ReadableFile
import io.github.jamal_wia.kmptoolkit.files.spi.WritableFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Counts the files opened through these ops and not closed yet: what a caller of the ops leaks, and nothing that
 * other code of the process opens. Safe from many threads.
 */
internal class CountingOps(private val real: FileSystemOps) : FileSystemOps by real {
    private val open: MutableStateFlow<Int> = MutableStateFlow(0)

    val openHandles: Int get() = open.value

    override fun createNew(path: String, protection: FileProtection, ownerOnly: Boolean): WritableFile =
        counted(real.createNew(path, protection, ownerOnly))

    override fun openForWrite(path: String): WritableFile = counted(real.openForWrite(path))

    override fun openForRead(path: String): ReadableFile {
        val file: ReadableFile = real.openForRead(path)
        val release: () -> Unit = opened()
        return object : ReadableFile by file {
            override fun close() {
                try {
                    file.close()
                } finally {
                    release()
                }
            }
        }
    }

    private fun counted(file: WritableFile): WritableFile {
        val release: () -> Unit = opened()
        return object : WritableFile by file {
            override fun close() {
                try {
                    file.close()
                } finally {
                    release()
                }
            }
        }
    }

    /** Counts one open file; the returned release counts it closed, once however often it is called. */
    private fun opened(): () -> Unit {
        open.update { it + 1 }
        val closed: MutableStateFlow<Boolean> = MutableStateFlow(false)
        return { if (closed.compareAndSet(expect = false, update = true)) open.update { it - 1 } }
    }
}
