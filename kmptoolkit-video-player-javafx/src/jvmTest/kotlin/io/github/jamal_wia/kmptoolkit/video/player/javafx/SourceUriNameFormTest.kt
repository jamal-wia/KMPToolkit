package io.github.jamal_wia.kmptoolkit.video.player.javafx

import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.text.Normalizer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The URI of a file whose name is not in Unicode normal form C keeps that name (a decomposed accent is percent-encoded as its own two
 * code points), where `File.toURI()` would compose it into another name; a name already in form C keeps what `toURI()` gives.
 */
class SourceUriNameFormTest {

    private fun uriOf(name: String): Pair<File, String> {
        val dir: File = Files.createTempDirectory("kmptoolkit-nameform").toFile()
        val file = File(dir, name).apply { writeBytes(byteArrayOf(0)) }
        try {
            return file to resolveSourceUri(VideoSource.File(file.path), ClassLoader.getSystemClassLoader())
        } finally {
            file.delete()
            dir.delete()
        }
    }

    @Test
    fun aDecomposedNameKeepsItsCodePointsInTheUri() {
        val name: String = Normalizer.normalize("\u00e9t\u00e9.mp4", Normalizer.Form.NFD)
        val (file: File, uri: String) = uriOf(name)

        assertTrue(uri.endsWith("/e%CC%81te%CC%81.mp4"), uri)
        assertEquals(name, File(URI(uri).path).name, "the decoded URI names the file as written: $uri for ${file.path}")
    }

    @Test
    fun aComposedNameKeepsWhatToUriGives() {
        val name: String = Normalizer.normalize("\u00e9t\u00e9.mp4", Normalizer.Form.NFC)
        val (file: File, uri: String) = uriOf(name)

        assertEquals(file.toURI().toString(), uri)
    }

    @Test
    fun anAsciiNameKeepsWhatToUriGives() {
        val (file: File, uri: String) = uriOf("plain name.mp4")

        assertEquals(file.toURI().toString(), uri)
    }
}
