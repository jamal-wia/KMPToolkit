package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.getOrNull
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.openWavWriter
import io.github.jamal_wia.kmptoolkit.files.FileAccess
import io.github.jamal_wia.kmptoolkit.files.createFileAccess
import io.github.jamal_wia.kmptoolkit.testsupport.TestPaths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFAudio.AVAudioFile
import platform.Foundation.NSURL
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID

internal class RecorderRealFilesIosTest : RecorderRealFilesTests() {
    override val files: FileAccess = createFileAccess()

    @OptIn(ExperimentalForeignApi::class)
    override fun newRoot(): String {
        // timing-hygiene-ignore: TH4 create the test makes its own uniquely named directory and lists nothing else
        val path = "${NSTemporaryDirectory().trimEnd('/')}/recorder-${NSUUID().UUIDString}"
        NSFileManager.defaultManager.createDirectoryAtPath(path, true, null, null)
        return path
    }

    @OptIn(ExperimentalForeignApi::class)
    override fun deleteTree(path: String) {
        NSFileManager.defaultManager.removeItemAtPath(path, null)
    }

    /** AVFoundation as the reference reader: finished files and files a killed process leaves. */
    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun avAudioFileReadsFinishedAndUnfinishedWavFiles() {
        for (sampleFormat in SampleFormat.entries) {
            for (finish in listOf(true, false)) {
                val path: String = TestPaths.join(root, "oracle-$sampleFormat-$finish.wav")
                val writer = checkNotNull(openWavWriter(files, path, PcmFormat(48_000, 2, sampleFormat)).getOrNull())
                writer.write(FloatArray(2_000) { 0.25f })
                writer.write(FloatArray(2_000) { -0.25f })
                if (finish) writer.finish()
                val read = AVAudioFile(forReading = NSURL.fileURLWithPath(path), error = null)
                assertEquals(2_000L, read.length, path)
                assertEquals(48_000.0, read.fileFormat.sampleRate, path)
                writer.finish()
            }
        }
    }
}
