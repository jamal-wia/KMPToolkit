package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.files.Paths

/**
 * Where recordings are written and how their file names are built.
 *
 * Every part of this is a parameter rather than a constant inside the library. A library that
 * hardcoded a directory would collide the moment two features of the same app — or two libraries
 * built on this one — recorded at the same time, and would leave a consumer no way to point
 * recordings at a cache directory they are willing to have evicted.
 *
 * @param directoryPath absolute directory to record into (absolute on the file system the code runs
 *   on: `/…` on a device, `C:\…` on a Windows JVM running host tests). `null` — the default — resolves to
 *   `<app-private files dir>/<directoryName>`, which is `Context.getFilesDir()` on Android and the
 *   app's `Documents` directory on iOS. Supply a path explicitly to record into a cache directory,
 *   an app-group container, or anywhere else you have write access to.
 * @param directoryName relative directory created under the app-private base directory when
 *   [directoryPath] is `null`. It may be nested (`"a/b"`) but must not start with `/` (that is what
 *   [directoryPath] is for) or contain a `.` or `..` segment, which could place recordings outside the
 *   app-private directory; such a name is rejected in `init`. `null` — the default — uses the consumer's own application id
 *   (Android `Context.getPackageName()`) or bundle identifier (iOS `CFBundleIdentifier`), so two
 *   apps that happen to share a directory (an app group, an SD card path) never write into each
 *   other's recordings. Ignored entirely when [directoryPath] is set.
 * @param fileNamePrefix leading part of a generated file name. The generated name is
 *   `"<prefix>_<epochMillis>_<token>.<extension>"`, e.g.
 *   `recording_1754000000000_9f3c0e5a1b7d4c2e8a6f0b1d3e5c7a9f.m4a`, where `<token>` is 32 random hex
 *   characters: the timestamp keeps names sortable, the token keeps them unique even for two
 *   recorders preparing in the same millisecond or after the wall clock stepped backwards. Only
 *   used for a file output without an explicit path. Must not be blank, and must not
 *   contain a path separator — a prefix is a name, not a nested path.
 */
public data class RecordingStorage(
    public val directoryPath: String? = null,
    public val directoryName: String? = null,
    public val fileNamePrefix: String = DEFAULT_FILE_NAME_PREFIX,
) {
    init {
        require(fileNamePrefix.isNotBlank()) { "fileNamePrefix must not be blank" }
        require(!fileNamePrefix.contains('/') && !fileNamePrefix.contains('\\')) {
            "fileNamePrefix must not contain a path separator, was '$fileNamePrefix'"
        }
        require(directoryPath == null || (directoryPath.isNotBlank() && Paths.isAbsolute(directoryPath))) {
            "directoryPath must be null or a non-blank absolute path"
        }
        require(directoryName == null || directoryName.isNotBlank()) {
            "directoryName must be null or a non-blank directory name"
        }
        require(
            directoryName == null ||
                // path-hygiene-ignore: PH5 directoryName is a logical name inside the app-private base, not a host path: '/' is its separator on every platform
                (!directoryName.startsWith('/') && directoryName.split('/').none { it == "." || it == ".." }),
        ) {
            "directoryName must be a relative directory inside the app-private base " +
                "(no leading '/', no '.' or '..' segment), was '$directoryName'"
        }
    }

    public companion object {
        /** `"recording"`. */
        public const val DEFAULT_FILE_NAME_PREFIX: String = "recording"
    }
}
