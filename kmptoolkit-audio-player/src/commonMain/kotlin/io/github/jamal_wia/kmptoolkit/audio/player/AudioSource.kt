package io.github.jamal_wia.kmptoolkit.audio.player

/**
 * What an [AudioPlayer] should load.
 *
 * The three cases exist because the three platforms resolve them through different APIs — a bundled
 * resource is not a file path, and a remote URL is streamed rather than read. Passing a URL string
 * as an [File] path (or the reverse) fails at load time with a platform error surfaced as
 * [PlayerState.Error], so pick the case that matches where the bytes actually live.
 *
 * Every kind is a plain class with value equality rather than a `data class`: a source can gain an
 * optional property in a minor release without breaking a consumer compiled against the previous
 * one (a data class's `copy` and `componentN` would change shape).
 */
public sealed interface AudioSource {

    /**
     * Audio shipped inside the app package: Android `assets/`, iOS bundle resources.
     *
     * @property path path relative to the platform's bundled-resource root, including the file
     *   extension (`"sounds/chime.mp3"`). On iOS the extension is required — it is what the bundle
     *   lookup matches on. See `docs/kmptoolkit-audio-player/05-platform-notes.md` for how each
     *   platform resolves it.
     */
    public class Asset(public val path: String) : AudioSource {

        override fun equals(other: Any?): Boolean = other is Asset && other.path == path

        override fun hashCode(): Int = path.hashCode()

        override fun toString(): String = "Asset(path=$path)"
    }

    /**
     * Audio already written to device storage.
     *
     * @property path absolute file path. Must not be blank: a blank path ends in [PlayerState.Error] with
     *   an `IllegalArgumentException`, without reaching the platform. The library never creates,
     *   downloads, or cleans up this
     *   file — see the "What this is not" section of `01-overview.md`.
     */
    public class File(public val path: String) : AudioSource {

        override fun equals(other: Any?): Boolean = other is File && other.path == path

        override fun hashCode(): Int = path.hashCode()

        override fun toString(): String = "File(path=$path)"
    }

    /**
     * Audio streamed from a URL.
     *
     * @property url absolute URL. Cleartext `http://` is blocked by default on both platforms;
     *   `05-platform-notes.md` states what the consuming app has to declare to allow it.
     */
    public class Remote(public val url: String) : AudioSource {

        override fun equals(other: Any?): Boolean = other is Remote && other.url == url

        override fun hashCode(): Int = url.hashCode()

        override fun toString(): String = "Remote(url=$url)"
    }
}
