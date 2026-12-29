package io.github.jamal_wia.kmptoolkit.scheduler.ringing

import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import io.github.jamal_wia.kmptoolkit.scheduler.ScheduledAlarm
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * The built-in ringing screen, in plain views. It holds no state of the ringing: it draws the ring of
 * [RingController] and answers like the notification's buttons.
 *
 * It shows the alarm it was opened for, and the newest one once another begins to ring. An alarm its
 * intent carries but no ring holds, because the process that posted it died, is drawn from the intent
 * until it is answered or its ring comes back.
 */
internal class AlarmRingActivity : Activity() {

    /** What is on screen. [detached]: no ring holds it. */
    private data class Content(val alarm: ScheduledAlarm, val presentation: RingPresentation, val detached: Boolean)

    private var scope: CoroutineScope? = null
    private var controller: RingController? = null

    private var opened: ScheduledAlarm? = null
    private var openedPresentation: RingPresentation? = null
    private var selected: String? = null
    private var known: Set<String> = emptySet()
    private var shown: Content? = null

    /** The ids whose button press is still being carried out. */
    private val acting: MutableSet<String> = mutableSetOf()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOverLockScreen()
        volumeControlStream = AudioManager.STREAM_ALARM
        val alarm: ScheduledAlarm? = RingAlarmCodec.read(intent)
        val current: RingController? = RingingDispatch.current()
        if (alarm == null || current == null) {
            // As the buttons do when the app no longer creates the ringing: silence the notification.
            if (alarm != null) {
                val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                manager.cancel(alarm.id, intent.getIntExtra(RingIntents.NOTIFICATION_ID, 0))
            }
            finishAndRemoveTask()
            return
        }
        controller = current
        open(current, alarm)
        // Until destroyed, not only while visible: an ended alarm must not be there on return.
        val watching = CoroutineScope(SupervisorJob() + current.main)
        scope = watching
        watching.launch {
            combine(current.core.ringing, current.core.answers) { _, _ -> }.collect { render() }
        }
        render()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val current: RingController = controller ?: return
        val alarm: ScheduledAlarm = RingAlarmCodec.read(intent) ?: return
        setIntent(intent)
        open(current, alarm)
        render()
    }

    override fun onDestroy() {
        scope?.cancel()
        super.onDestroy()
    }

    private fun open(current: RingController, alarm: ScheduledAlarm) {
        opened = alarm
        openedPresentation = null
        selected = alarm.id
        known = current.core.ringing.value.rings.map { it.id }.toSet()
    }

    private fun render() {
        val current: RingController = controller ?: return
        val alarm: ScheduledAlarm = opened ?: return
        if (isFinishing) return
        val rings: List<Ring> = current.core.ringing.value.rings
        rings.lastOrNull { it.id !in known }?.let { selected = it.id }
        known = rings.map { it.id }.toSet()
        val ring: Ring? = rings.firstOrNull { it.id == selected } ?: rings.lastOrNull()
        val content: Content = when {
            ring != null -> Content(ring.alarm, ring.presentation, detached = false)
            !current.core.isAnswered(alarm) -> {
                val presentation: RingPresentation =
                    openedPresentation ?: current.present(alarm).also { openedPresentation = it }
                Content(alarm, presentation, detached = true)
            }

            else -> {
                finishAndRemoveTask()
                return
            }
        }
        if (content == shown) return
        shown = content
        setContentView(viewOf(content))
    }

    private fun press(action: String, content: Content) {
        val current: RingController = controller ?: return
        val id: String = content.alarm.id
        if (!acting.add(id)) return
        // The controller's scope: closing the screen must not cancel the answer.
        val answer: Job = current.scope.launch {
            current.onAction(action, content.alarm, ofThisProcess = !content.detached)
        }
        scope?.launch {
            answer.join()
            acting -= id
        }
    }

    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun viewOf(content: Content): View {
        val presentation: RingPresentation = content.presentation
        val column = LinearLayout(this)
        column.orientation = LinearLayout.VERTICAL
        column.gravity = Gravity.CENTER
        val padding: Int = dp(PADDING_DP)
        column.setPadding(padding, padding, padding, padding)

        val clock = TextClock(this)
        style(clock, android.R.attr.textAppearanceLarge)
        clock.setTextSize(TypedValue.COMPLEX_UNIT_SP, CLOCK_SP)
        add(column, clock)
        val title: TextView = text(presentation.title, android.R.attr.textAppearanceLarge)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) title.isAccessibilityHeading = true
        add(column, title)
        presentation.body?.let { add(column, text(it, android.R.attr.textAppearanceMedium)) }

        presentation.snooze?.let { add(column, button(it.label, RingIntents.ACTION_SNOOZE, content)) }
        if (presentation.stopLabel.isNotBlank()) {
            add(column, button(presentation.stopLabel, RingIntents.ACTION_STOP, content))
        }

        val root = ScrollView(this)
        root.isFillViewport = true
        root.fitsSystemWindows = true
        root.addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        // Without a stop text there can be no button, so, as with the notification, a touch stops.
        if (presentation.stopLabel.isBlank()) column.setOnClickListener { press(RingIntents.ACTION_STOP, content) }
        return root
    }

    private fun text(value: String, appearance: Int): TextView {
        val view = TextView(this)
        style(view, appearance)
        view.text = value
        return view
    }

    /** The theme's text appearance [attribute], so that an app's theme decides it. */
    private fun style(view: TextView, attribute: Int) {
        val value = TypedValue()
        if (theme.resolveAttribute(attribute, value, true)) view.setTextAppearance(value.resourceId)
        view.gravity = Gravity.CENTER
    }

    private fun button(label: String, action: String, content: Content): Button {
        val button = Button(this)
        button.text = label
        button.minHeight = dp(BUTTON_DP)
        content.presentation.tintArgb?.let { tint ->
            button.backgroundTintList = ColorStateList.valueOf(tint)
            button.setTextColor(if (Color.luminance(tint) > LIGHT) Color.BLACK else Color.WHITE)
        }
        button.setOnClickListener { press(action, content) }
        return button
    }

    private fun add(column: LinearLayout, view: View) {
        val params = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        params.topMargin = dp(GAP_DP)
        column.addView(view, params)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val PADDING_DP: Int = 24
        const val GAP_DP: Int = 16
        const val BUTTON_DP: Int = 64
        const val CLOCK_SP: Float = 64f

        /** Above this relative luminance black reads better than white. */
        const val LIGHT: Float = 0.179f
    }
}
