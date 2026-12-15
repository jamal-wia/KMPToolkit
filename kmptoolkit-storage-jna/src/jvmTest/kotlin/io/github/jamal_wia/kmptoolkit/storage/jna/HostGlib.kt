package io.github.jamal_wia.kmptoolkit.storage.jna

import com.sun.jna.NativeLibrary

/**
 * Where the GLib family of the host can be: a Linux box by soname, a Mac with Homebrew's glib, a Windows box with
 * MSYS2's `mingw-w64-x86_64-glib2` in its default root. The tests over the real libraries are the same everywhere.
 */
internal object HostGlib {
    fun glib(): String? = load("libglib-2.0.so.0", "libglib-2.0.0.dylib", "libglib-2.0-0.dll")

    fun gobject(): String? = load("libgobject-2.0.so.0", "libgobject-2.0.0.dylib", "libgobject-2.0-0.dll")

    fun gio(): String? = load("libgio-2.0.so.0", "libgio-2.0.0.dylib", "libgio-2.0-0.dll")

    private fun load(soname: String, dylib: String, dll: String): String? = listOf(
        soname,
        "/opt/homebrew/lib/$dylib",
        "/usr/local/lib/$dylib",
        // A full path: Windows then also looks beside the library for the ones it depends on (libintl, libffi, ...).
        "C:\\msys64\\mingw64\\bin\\$dll",
    ).firstOrNull { name: String ->
        try {
            NativeLibrary.getInstance(name)
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }
}
