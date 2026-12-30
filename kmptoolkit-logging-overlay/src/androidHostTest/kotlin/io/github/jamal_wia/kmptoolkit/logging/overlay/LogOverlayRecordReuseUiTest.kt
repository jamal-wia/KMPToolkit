package io.github.jamal_wia.kmptoolkit.logging.overlay

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import io.github.jamal_wia.kmptoolkit.logging.LogLevel
import kotlin.test.Test
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The overlay buffer and panel with a hostile throwable and with ids reused after clear. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(ExperimentalTestApi::class)
class LogOverlayRecordReuseUiTest {

    @Test
    fun `a throwable whose text cannot be built does not break the sink or the buffer`() {
        val state = LogOverlayState(maxRecords = 3)
        val hostile = object : RuntimeException() {
            override val message: String get() = throw IllegalStateException("no message")
            override fun toString(): String = throw IllegalStateException("no text")
        }

        runCatching { state.record(LogLevel.ERROR, "T", "m", hostile) }
        state.record(LogLevel.INFO, "T", "after")

        assertTrue(state.records.value.any { it.message == "after" })
    }

    @Test
    fun `an expanded row does not survive clear to expand the record that reuses its id`() = runComposeUiTest {
        val state = LogOverlayState()
        state.record(LogLevel.ERROR, "Net", "first", IllegalStateException("first-trace"))
        setContent { LogOverlayPanel(state = state) }

        onNodeWithText("[Net] first").performClick()
        onNodeWithText("first-trace", substring = true).assertIsDisplayed()

        state.clear()
        state.record(LogLevel.ERROR, "Net", "second", IllegalStateException("second-trace"))
        waitForIdle()

        onNodeWithText("[Net] second").assertIsDisplayed()
        onNodeWithText("second-trace", substring = true).assertDoesNotExist()
    }
}
