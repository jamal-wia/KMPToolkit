package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * `createVlcjAudioPlayer`: "vlcArgs ... Copied at creation", "assetDirectories ... Copied at creation". The public
 * factory is observed through lists that count how often they are read; nothing here prepares, so libVLC is not reached.
 */
class VlcFactoryCopiesAdvB9Test {

    private class CountingList(private val items: List<String>) : AbstractList<String>() {
        var reads: Int = 0

        override val size: Int
            get() {
                reads++
                return items.size
            }

        override fun get(index: Int): String {
            reads++
            return items[index]
        }
    }

    @Test
    fun `the public factory reads both lists while it creates the player`() {
        val arguments = CountingList(listOf("--no-video-title-show"))
        val directories = CountingList(listOf("sounds"))

        val player: AudioPlayer = createVlcjAudioPlayer(vlcArgs = arguments, assetDirectories = directories)
        try {
            assertTrue(arguments.reads > 0, "the libVLC arguments were not taken at creation")
            assertTrue(directories.reads > 0, "the asset directories were not taken at creation")
        } finally {
            player.release()
        }
    }
}
