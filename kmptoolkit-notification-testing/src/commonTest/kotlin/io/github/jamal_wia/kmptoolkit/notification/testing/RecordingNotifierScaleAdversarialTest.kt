package io.github.jamal_wia.kmptoolkit.notification.testing

import io.github.jamal_wia.kmptoolkit.notification.LocalNotification
import io.github.jamal_wia.kmptoolkit.notification.NotificationChannelSpec
import io.github.jamal_wia.kmptoolkit.notification.NotificationProgress
import io.github.jamal_wia.kmptoolkit.notification.NotificationResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlinx.coroutines.test.runTest

/** The two samples of the testing guide for RecordingNotifier, run as written. */
class RecordingNotifierScaleAdversarialTest {

    private class DownloadPresenter(private val notifier: RecordingNotifier) {
        suspend fun onProgress(percent: Int) {
            notifier.post("download", LocalNotification("Downloading", "$percent", NotificationChannelSpec("d", "D"), progress = NotificationProgress.Determinate(percent)))
        }

        suspend fun onFinished() {
            notifier.post("download", LocalNotification("Download complete", "file", NotificationChannelSpec("d", "D")))
        }

        suspend fun run(): String {
            onProgress(10)
            onFinished()
            return "Success"
        }
    }

    @Test
    fun theTwoSamplesOfTheTestingGuideRunAsWritten() = runTest {
        val notifier = RecordingNotifier()
        val presenter = DownloadPresenter(notifier)
        presenter.onProgress(50)
        presenter.onFinished()
        assertEquals(1, notifier.showing.size)
        assertEquals("Download complete", notifier.showing.getValue("download").title)
        assertEquals(2, notifier.posted.size)

        val denied = RecordingNotifier(result = NotificationResult.PermissionDenied)
        assertEquals("Success", DownloadPresenter(denied).run())
        assertEquals(0, denied.showing.size, "a refused post never reaches the screen")
        assertEquals(2, denied.posted.size, "but every attempt is recorded")
        assertSame(io.github.jamal_wia.kmptoolkit.notification.NotificationOptions.DEFAULT, denied.posted.last().options)
    }
}
