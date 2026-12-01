package io.github.jamal_wia.kmptoolkit.audio.player.javafx

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Media written by the real-media tests of competition unit RM into a directory of their own. */
internal object GeneratedMedia {

    /** A 16-bit PCM mono WAV of [durationMs] of a sine tone at [toneHz], written to [file]. */
    fun toneWav(file: File, durationMs: Long, sampleRate: Int = 22_050, toneHz: Double = 440.0): File {
        val samples: Int = (sampleRate * durationMs / 1_000L).toInt()
        val data: ByteBuffer = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (index in 0 until samples) {
            val value: Double = sin(2.0 * PI * toneHz * index / sampleRate) * 0.2
            data.putShort((value * Short.MAX_VALUE).roundToInt().toShort())
        }
        file.writeBytes(wavHeader(sampleRate, samples * 2) + data.array())
        return file
    }

    private fun wavHeader(sampleRate: Int, dataBytes: Int): ByteArray {
        val header: ByteBuffer = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVE".toByteArray())
        header.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2)
            .putShort(2).putShort(16)
        header.put("data".toByteArray()).putInt(dataBytes)
        return header.array()
    }

    /**
     * An MP3 of [copies] times the frames of the checked-in one-second tone (its ID3 tag and its `Info` frame dropped, so
     * no header claims a length), written to [file]. MP3 is a plain stream of frames, so the result is a valid file of
     * about [copies] seconds.
     */
    fun longMp3(file: File, copies: Int): File {
        val bytes: ByteArray = AudioClips::class.java.classLoader.getResourceAsStream(AudioClips.MP3)!!.use { it.readBytes() }
        val tagEnd: Int = if (bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()) {
            10 + ((bytes[6].toInt() and 0x7f) shl 21 or (bytes[7].toInt() and 0x7f shl 14) or
                (bytes[8].toInt() and 0x7f shl 7) or (bytes[9].toInt() and 0x7f))
        } else {
            0
        }
        val firstFrame: Int = (tagEnd until bytes.size - 1).first { isSync(bytes, it) }
        // The first frame carries the Info header; the audio starts at the next sync after it.
        val secondFrame: Int = (firstFrame + 4 until bytes.size - 1).first { isSync(bytes, it) }
        val frames: ByteArray = bytes.copyOfRange(secondFrame, bytes.size)
        val out = ByteArrayOutputStream()
        repeat(copies) { out.write(frames) }
        file.writeBytes(out.toByteArray())
        return file
    }

    private fun isSync(bytes: ByteArray, at: Int): Boolean =
        bytes[at] == 0xFF.toByte() && (bytes[at + 1].toInt() and 0xE0) == 0xE0
}

/** Waits (flow wait, hard bound) until the state matches [predicate]. */
internal fun AudioPlayer.awaitState(predicate: (PlayerState) -> Boolean): PlayerState = runBlocking {
    withTimeout(HANG_MS) { stateFlow.first(predicate) }
}

/**
 * Whether the published playhead advances [advanceMs] from the lowest value it shows, within [windowMs]. A frozen
 * playhead publishes nothing new, so the flow wait runs out: `false`.
 */
internal fun AudioPlayer.playheadMoves(advanceMs: Long = 300L, windowMs: Long = 5_000L): Boolean = runBlocking {
    var lowest: Long = playbackPositionFlow.value
    withTimeoutOrNull(windowMs) {
        playbackPositionFlow.first { position: Long ->
            if (position < lowest) lowest = position
            position - lowest >= advanceMs
        }
    } != null
}

/** The documented recovery of a held playhead: a seek to where it stands. Returns whether it then moved. */
internal fun AudioPlayer.recoverHeld(): Boolean {
    seekTo(playbackPositionFlow.value)
    return playheadMoves()
}

/** A rest between two user actions; the premise of a trial, nothing waits on it. */
internal fun userRest(ms: Long) {
    // timing-hygiene-ignore: TH1 inject the user's pause between two taps is the premise of the trial
    Thread.sleep(ms)
}
