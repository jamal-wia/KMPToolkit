package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import java.io.DataInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Adversarial round 7, unit B, character contract-lawyer.
 *
 * Sentences: docs/kmptoolkit-audio-player-vlcj/01-overview.md "Runtime | JDK 21, VLC 3.x ..." and 05-platform-notes.md
 * "JDK 21 or newer": every class this artifact runs on its path (its own, the bridge, the audio core, the VLCJ video
 * engine, the core marker) must be loadable by a JDK 21 JVM, so none may be compiled for a newer class file version.
 */
class Jdk21ClassFilesAdvB7Test {

    private fun majorVersion(className: String): Int {
        val resource: String = className.replace('.', '/') + ".class"
        val stream = checkNotNull(javaClass.classLoader.getResourceAsStream(resource)) { "class file not found: $resource" }
        DataInputStream(stream).use { input: DataInputStream ->
            assertEquals(0xCAFEBABE.toInt(), input.readInt(), "$resource is not a class file")
            input.readUnsignedShort()
            return input.readUnsignedShort()
        }
    }

    @Test
    fun `every class on the vlcj audio path is a Java 21 class file`() {
        val names: List<String> = listOf(
            "io.github.jamal_wia.kmptoolkit.audio.player.vlcj.VlcjAudioPlayerKt",
            "io.github.jamal_wia.kmptoolkit.audio.player.vlcj.VlcAudioPlayerException",
            "io.github.jamal_wia.kmptoolkit.audio.player.bridge.VideoBackedPlaybackEngine",
            "io.github.jamal_wia.kmptoolkit.audio.player.bridge.VideoBackedPlaybackEngineKt",
            "io.github.jamal_wia.kmptoolkit.audio.player.EngineAudioPlayer",
            "io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine",
            "io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcjVideoEngine",
            "io.github.jamal_wia.kmptoolkit.video.player.vlcj.VlcjVideoEngineFactoryKt",
            "io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine",
            "io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi",
        )
        val versions: Map<String, Int> = names.associateWith { majorVersion(it) }
        // control: the reader sees a real version (Java 8 is 52, Java 21 is 65), so a newer class file would show
        assertTrue(versions.values.all { it in 52..80 }, "control: implausible class file versions: $versions")
        val tooNew: Map<String, Int> = versions.filterValues { it > 65 }
        assertEquals(emptyMap(), tooNew, "class files newer than Java 21 (65) on the JDK 21 artifact's path")
    }
}
