package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import kotlin.test.Test
import kotlin.test.assertEquals

/** [renderSize]: a frame is the picture, not the decoder's padded buffer, and a changed resolution is followed. */
class VlcjRenderSizeTest {

    @Test
    fun `decoder padding is cut off`() {
        assertEquals(VideoSize(64, 48), renderSize(64, 66, VideoSize(64, 48)))
        assertEquals(VideoSize(1920, 1080), renderSize(1920, 1090, VideoSize(1920, 1080)))
        assertEquals(VideoSize(1918, 1080), renderSize(1920, 1080, VideoSize(1918, 1080)))
    }

    @Test
    fun `a buffer that is not the parsed picture plus padding is taken as offered`() {
        assertEquals(VideoSize(1280, 720), renderSize(1280, 720, VideoSize(640, 360)))
        assertEquals(VideoSize(320, 180), renderSize(320, 180, VideoSize(640, 360)))
        assertEquals(VideoSize(64, 112), renderSize(64, 112, VideoSize(64, 48)))
        assertEquals(VideoSize(64, 66), renderSize(64, 66, null))
    }
}
