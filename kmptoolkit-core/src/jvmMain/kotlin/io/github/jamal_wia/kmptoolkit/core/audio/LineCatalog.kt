@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.core.audio

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.Line
import javax.sound.sampled.LineUnavailableException
import javax.sound.sampled.Mixer
import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.TargetDataLine

/** An open capture line, as much of `TargetDataLine` as the stream uses. */
internal interface CaptureLine {
    fun start()

    /** Also makes a blocked [read] return. */
    fun stop()

    fun flush()

    fun read(buffer: ByteArray, length: Int): Int

    fun close()
}

/** An open playback line, as much of `SourceDataLine` as the stream uses. */
internal interface RenderLine {
    fun start()

    /** Also makes a blocked [write] return. */
    fun stop()

    fun flush()

    fun write(buffer: ByteArray, offset: Int, length: Int): Int

    /** Frames the line has played since it was opened. */
    val framePosition: Long

    /** The frames the line's own buffer holds. */
    val bufferFrames: Long

    fun close()
}

/** The machine's mixers: the only part of the Java Sound host that needs a sound card. */
internal interface LineCatalog {
    fun devices(): List<DesktopDevice>

    /** Only the names of the mixers: a look cheap enough to take every second. */
    fun deviceNames(): List<String>

    /** @throws DesktopAudioException */
    fun openCapture(deviceId: String?, format: DesktopStreamFormat, bufferFrames: Int): CaptureLine

    /** @throws DesktopAudioException */
    fun openRender(deviceId: String?, format: DesktopStreamFormat, bufferFrames: Int): RenderLine
}

internal fun DesktopStreamFormat.toAudioFormat(): AudioFormat {
    val encoding: AudioFormat.Encoding = when (sampleFormat) {
        DesktopSampleFormat.INT16, DesktopSampleFormat.INT24, DesktopSampleFormat.INT32 ->
            AudioFormat.Encoding.PCM_SIGNED
        DesktopSampleFormat.FLOAT32 -> AudioFormat.Encoding.PCM_FLOAT
    }
    val rate: Float = sampleRate.toFloat()
    return AudioFormat(encoding, rate, sampleFormat.bytes * 8, channelCount, channelCount * sampleFormat.bytes, rate, false)
}

/** A playback line holds this many blocks: enough that a late thread is not heard, and it is what sets the latency. */
private const val BUFFERED_BLOCKS: Int = 4

/**
 * The buffer to ask a line for, in bytes. A capture line holds a second: a `read` returns as soon as one block is there,
 * so this adds no latency, and a reader held up by a garbage collection or a busy machine loses nothing, which Java
 * Sound would not report. [maximum] is the line's limit, 0 or less when it has none.
 */
internal fun lineBufferBytes(format: DesktopStreamFormat, blockFrames: Int, capture: Boolean, maximum: Int): Int {
    val frameBytes: Int = format.channelCount * format.sampleFormat.bytes
    val blocks: Int = blockFrames * BUFFERED_BLOCKS
    val frames: Int = if (capture) maxOf(format.sampleRate, blocks) else blocks
    val wanted: Int = frames * frameBytes
    return if (maximum > 0) minOf(wanted, maximum - maximum % frameBytes) else wanted
}

/**
 * What a line that could not be had means. The exception says nothing but its message: a sandbox that denies audio, a
 * missing device permission and an unplugged device raise it too, so only a message that says so is "busy".
 */
internal fun lineFailure(error: LineUnavailableException): DesktopAudioError {
    val message: String = error.message.orEmpty()
    val busy: Boolean = message.contains("busy", ignoreCase = true) || message.contains("in use", ignoreCase = true)
    return if (busy) DesktopAudioError.BUSY else DesktopAudioError.FAILED
}

/** [LineCatalog] over `AudioSystem`. */
internal object SystemLineCatalog : LineCatalog {

    private class Entry(val device: DesktopDevice, val info: Mixer.Info)

    private fun entries(): List<Entry> {
        val seen: MutableMap<String, Int> = mutableMapOf()
        return AudioSystem.getMixerInfo().mapNotNull { info ->
            val mixer: Mixer = AudioSystem.getMixer(info)
            val input: Boolean = mixer.targetLineInfo.any { it.carries(TargetDataLine::class.java) }
            val output: Boolean = mixer.sourceLineInfo.any { it.carries(SourceDataLine::class.java) }
            if (!input && !output) return@mapNotNull null
            // Java Sound has no device id: the name is one, numbered when two devices share it.
            val count: Int = (seen[info.name] ?: 0) + 1
            seen[info.name] = count
            val id: String = if (count == 1) info.name else "${info.name} #$count"
            Entry(DesktopDevice(id, info.name, input, output), info)
        }
    }

    private fun Line.Info.carries(type: Class<*>): Boolean = type.isAssignableFrom(lineClass)

    override fun devices(): List<DesktopDevice> = entries().map { it.device }

    override fun deviceNames(): List<String> = AudioSystem.getMixerInfo().map { it.name }

    private fun mixerFor(deviceId: String?, input: Boolean): Mixer.Info? {
        val candidates: List<Entry> = entries().filter { if (input) it.device.isInput else it.device.isOutput }
        if (deviceId == null) {
            if (candidates.isEmpty()) throw DesktopAudioException(DesktopAudioError.DEVICE_NOT_FOUND)
            return null
        }
        return candidates.firstOrNull { it.device.id == deviceId }?.info
            ?: throw DesktopAudioException(DesktopAudioError.DEVICE_NOT_FOUND)
    }

    private fun <L> guarded(open: () -> L): L = try {
        open()
    } catch (error: DesktopAudioException) {
        throw error
    } catch (error: LineUnavailableException) {
        throw DesktopAudioException(lineFailure(error), error)
    } catch (error: SecurityException) {
        throw DesktopAudioException(DesktopAudioError.PERMISSION_DENIED, error)
    } catch (error: IllegalArgumentException) {
        throw DesktopAudioException(DesktopAudioError.UNSUPPORTED_FORMAT, error)
    } catch (error: Exception) {
        throw DesktopAudioException(DesktopAudioError.FAILED, error)
    }

    override fun openCapture(deviceId: String?, format: DesktopStreamFormat, bufferFrames: Int): CaptureLine = guarded {
        val audio: AudioFormat = format.toAudioFormat()
        val info: Mixer.Info? = mixerFor(deviceId, input = true)
        val line: TargetDataLine =
            if (info == null) AudioSystem.getTargetDataLine(audio) else AudioSystem.getTargetDataLine(audio, info)
        line.open(audio, bufferBytes(line, format, bufferFrames, capture = true))
        object : CaptureLine {
            override fun start() = line.start()

            override fun stop() = line.stop()

            override fun flush() = line.flush()

            override fun read(buffer: ByteArray, length: Int): Int = line.read(buffer, 0, length)

            override fun close() = line.close()
        }
    }

    override fun openRender(deviceId: String?, format: DesktopStreamFormat, bufferFrames: Int): RenderLine = guarded {
        val audio: AudioFormat = format.toAudioFormat()
        val info: Mixer.Info? = mixerFor(deviceId, input = false)
        val line: SourceDataLine =
            if (info == null) AudioSystem.getSourceDataLine(audio) else AudioSystem.getSourceDataLine(audio, info)
        line.open(audio, bufferBytes(line, format, bufferFrames, capture = false))
        object : RenderLine {
            override fun start() = line.start()

            override fun stop() = line.stop()

            override fun flush() = line.flush()

            override fun write(buffer: ByteArray, offset: Int, length: Int): Int = line.write(buffer, offset, length)

            override val framePosition: Long get() = line.longFramePosition

            override val bufferFrames: Long =
                (line.bufferSize / (format.channelCount * format.sampleFormat.bytes)).toLong()

            override fun close() = line.close()
        }
    }

    private fun bufferBytes(line: DataLine, format: DesktopStreamFormat, frames: Int, capture: Boolean): Int =
        lineBufferBytes(format, frames, capture, (line.lineInfo as? DataLine.Info)?.maxBufferSize ?: 0)
}
