package io.github.jamal_wia.kmptoolkit.storage.internal.desktop

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import io.github.jamal_wia.kmptoolkit.testsupport.PathSyntax
import io.github.jamal_wia.kmptoolkit.testsupport.TestFs
import io.github.jamal_wia.kmptoolkit.testsupport.TestHost
import java.io.File
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * How many open handles this process has on files in [directory], counting every handle of one file, for a
 * before/after comparison. POSIX has no cheap way to tell one descriptor from another, so there it is the process
 * descriptor count. Windows lists the handles of this process (`NtQueryInformationProcess`) and keeps the disk files
 * whose final path lies in [directory].
 */
internal fun openHandleCount(directory: File): Long {
    if (TestHost.pathSyntax == PathSyntax.POSIX) return TestFs.requireOpenDescriptorCount()
    // A hang guard, not a verdict: asking the type of a synchronous pipe that somebody is reading blocks on Windows.
    return CompletableFuture.supplyAsync { windowsHandleCount(directory) }.get(HANG_BOUND_SECONDS, TimeUnit.SECONDS)
}

private interface NtDll : Library {
    fun NtQueryInformationProcess(process: Pointer, informationClass: Int, information: Pointer, length: Int, returned: IntByReference): Int
}

private interface Kernel32Handles : Library {
    fun GetCurrentProcess(): Pointer
    fun GetStdHandle(which: Int): Pointer?
    fun GetFileType(handle: Pointer): Int
    fun GetFinalPathNameByHandleW(handle: Pointer, path: CharArray, length: Int, flags: Int): Int
}

private fun windowsHandleCount(directory: File): Long {
    val ntdll: NtDll = Native.load("ntdll", NtDll::class.java)
    val kernel: Kernel32Handles = Native.load("kernel32", Kernel32Handles::class.java)
    val root: Path = directory.toPath().toRealPath()
    val standard: Set<Long> = listOf(-10, -11, -12)
        .mapNotNull { which: Int -> kernel.GetStdHandle(which)?.let(Pointer::nativeValue) }
        .toSet()

    var size = 1L shl 16
    var table: Memory
    while (true) {
        table = Memory(size)
        val returned = IntByReference()
        val status: Int = ntdll.NtQueryInformationProcess(kernel.GetCurrentProcess(), PROCESS_HANDLE_INFORMATION, table, size.toInt(), returned)
        if (status == 0) break
        check(status == STATUS_INFO_LENGTH_MISMATCH) { "NtQueryInformationProcess failed: 0x${status.toUInt().toString(16)}" }
        size *= 2
    }

    val count: Long = table.getLong(0L)
    val path = CharArray(PATH_CAPACITY)
    var open = 0L
    for (index: Long in 0L until count) {
        val value: Long = table.getLong(HEADER_BYTES + index * ENTRY_BYTES)
        if (value in standard) continue
        val handle = Pointer(value)
        if (kernel.GetFileType(handle) != FILE_TYPE_DISK) continue
        val length: Int = kernel.GetFinalPathNameByHandleW(handle, path, path.size, 0)
        if (length <= 0 || length >= path.size) continue
        // Windows compares path elements without regard to case.
        if (Paths.get(String(path, 0, length).removePrefix("\\\\?\\")).startsWith(root)) open++
    }
    return open
}

private const val PROCESS_HANDLE_INFORMATION: Int = 51
private const val STATUS_INFO_LENGTH_MISMATCH: Int = -0x3FFFFFFC
private const val FILE_TYPE_DISK: Int = 1
private const val PATH_CAPACITY: Int = 32_768
private const val HEADER_BYTES: Long = 16L
private const val ENTRY_BYTES: Long = 40L
private const val HANG_BOUND_SECONDS: Long = 60L
