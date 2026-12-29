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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
    private var views: Views? = null

    private var opened: ScheduledAlarm? = null
    private var openedPresentation: RingPresentation? = null

    /** The alarm whose presentation is being asked for. */
    private var resolving: ScheduledAlarm? = null
    private var selected: String? = null
    private var known: Set<String> = emptySet()
    private var shown: Content? = null

    /** While active, presses are ignored: they were aimed at the alarm shown a moment ago. */
    private var settling: Job? = null

    /** The presses the core has not decided yet, as action and id. */
    private val acting: MutableSet<Pair<String, String>> = mutableSetOf()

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
        views = Views()
        open(current, alarm)
        // A recreation, by a rotation say, must not go back to the alarm the screen was opened for.
        savedInstanceState?.getString(SELECTED)?.let { selected = it }
        savedInstanceState?.getStringArray(KNOWN)?.let { known = it.toSet() }
        // Until destroyed, not only while visible: an ended alarm must not be there on return.
        val watching = CoroutineScope(SupervisorJob() + current.main)
        scope = watching
        watching.launch {
            combine(current.core.ringing, current.core.answers) { _, _ -> }.collect { render() }
        }
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(SELECTED, selected)
        outState.putStringArray(KNOWN, known.toTypedArray())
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
        resolving = null
        selected = alarm.id
        known = current.core.ringing.value.rings.map { it.id }.toSet()
    }

    /**
     * Draws the latest state. One accepted gap: when the service's own alarm ends and a new one is added
     * within one main-thread turn, the service moves its notification to the new alarm, an update that
     * opens no screen. That alarm still sounds; closing the gap would cost a duplicate notification or a
     * moment out of the foreground.
     */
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
                val presentation: RingPresentation = openedPresentation ?: return resolve(current, alarm)
                Content(alarm, presentation, detached = true)
            }

            else -> {
                finishAndRemoveTask()
                return
            }
        }
        val before: Content? = shown
        if (content == before) return
        if (before != null && before.alarm.id != content.alarm.id) settle()
        shown = content
        views?.show(content)
    }

    /** Asks the app off the main thread, then draws. */
    private fun resolve(current: RingController, alarm: ScheduledAlarm) {
        if (resolving == alarm) return
        resolving = alarm
        val asked: Deferred<RingPresentation> = current.scope.async { current.present(alarm) }
        scope?.launch {
            val presentation: RingPresentation = asked.await()
            if (resolving !== alarm) return@launch
            openedPresentation = presentation
            render()
        }
    }

    private fun settle() {
        settling?.cancel()
        settling = scope?.launch { delay(SETTLE) }
    }

    private fun press(action: String) {
        val current: RingController = controller ?: return
        val content: Content = shown ?: return
        if (settling?.isActive == true) return
        val press: Pair<String, String> = action to content.alarm.id
        if (!acting.add(press)) return
        // The controller's scope: closing the screen must not cancel the answer.
        val decided: Job = current.scope.launch {
            current.guarded { current.answer(action, content.alarm, ofThisProcess = !content.detached) }
        }
        scope?.launch {
            decided.join()
            acting -= press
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

    /**
     * The views, made once and updated, so that accessibility focus stays on them. The clock and the
     * texts scroll; the buttons stay below them, always in reach.
     */
    private inner class Views {

        private val root = LinearLayout(this@AlarmRingActivity)
        private val texts = LinearLayout(this@AlarmRingActivity)
        private val title: TextView
        private val body: TextView
        private val snooze: Button
        private val stop: Button
        private val plainTint: ColorStateList?
        private val plainColors: ColorStateList

        init {
            val context: Context = this@AlarmRingActivity
            val padding: Int = dp(PADDING_DP)
            texts.orientation = LinearLayout.VERTICAL
            texts.gravity = Gravity.CENTER
            texts.setPadding(padding, padding, padding, 0)
            val clock = TextClock(context)
            style(clock, android.R.attr.textAppearanceLarge)
            clock.setTextSize(TypedValue.COMPLEX_UNIT_SP, CLOCK_SP)
            add(texts, clock)
            title = text(android.R.attr.textAppearanceLarge)
            title.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) title.isAccessibilityHeading = true
            add(texts, title)
            body = text(android.R.attr.textAppearanceMedium)
            add(texts, body)

            val scroll = ScrollView(context)
            scroll.isFillViewport = true
            scroll.addView(texts, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

            // Side by side where the window is low.
            val low: Boolean = resources.configuration.screenHeightDp < LOW_WINDOW_DP
            val buttons = LinearLayout(context)
            buttons.orientation = if (low) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            buttons.setPadding(padding, 0, padding, padding)
            snooze = button(RingIntents.ACTION_SNOOZE)
            stop = button(RingIntents.ACTION_STOP)
            plainTint = stop.backgroundTintList
            plainColors = stop.textColors
            for (button: Button in listOf(snooze, stop)) {
                if (low) {
                    val params = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                    params.topMargin = dp(GAP_DP)
                    buttons.addView(button, params)
                } else {
                    add(buttons, button)
                }
            }

            root.orientation = LinearLayout.VERTICAL
            // Until there is something to write, so that no blank button is seen or read out.
            root.visibility = View.INVISIBLE
            root.fitsSystemWindows = true
            root.addView(scroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
            root.addView(buttons, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            setContentView(root)
        }

        fun show(content: Content) {
            val presentation: RingPresentation = content.presentation
            root.visibility = View.VISIBLE
            write(title, presentation.title)
            write(body, presentation.body)
            write(snooze, presentation.snooze?.label)
            write(stop, presentation.stopLabel.takeIf { it.isNotBlank() })
            tint(snooze, presentation.tintArgb)
            tint(stop, presentation.tintArgb)
            // Without a stop text there can be no button, so, as with the notification, a touch stops.
            if (presentation.stopLabel.isBlank()) {
                texts.setOnClickListener { press(RingIntents.ACTION_STOP) }
            } else {
                texts.setOnClickListener(null)
                texts.isClickable = false
            }
        }

        /** Null hides [view]. An unchanged text is left alone, so that it is not announced again. */
        private fun write(view: TextView, value: String?) {
            view.visibility = if (value == null) View.GONE else View.VISIBLE
            if (value != null && view.text.toString() != value) view.text = value
        }

        private fun text(appearance: Int): TextView {
            val view = TextView(this@AlarmRingActivity)
            style(view, appearance)
            return view
        }

        /** The theme's text appearance [attribute], so that an app's theme decides it. */
        private fun style(view: TextView, attribute: Int) {
            val value = TypedValue()
            if (theme.resolveAttribute(attribute, value, true)) view.setTextAppearance(value.resourceId)
            view.gravity = Gravity.CENTER
        }

        private fun button(action: String): Button {
            val button = Button(this@AlarmRingActivity)
            button.minHeight = dp(BUTTON_DP)
            button.setOnClickListener { press(action) }
            return button
        }

        private fun tint(button: Button, tint: Int?) {
            if (tint == null) {
                button.backgroundTintList = plainTint
                button.setTextColor(plainColors)
            } else {
                button.backgroundTintList = ColorStateList.valueOf(tint)
                button.setTextColor(if (Color.luminance(tint) > LIGHT) Color.BLACK else Color.WHITE)
            }
        }

        private fun add(column: LinearLayout, view: View) {
            val params = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            params.topMargin = dp(GAP_DP)
            column.addView(view, params)
        }

        private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    }

    private companion object {
        const val SELECTED: String = "kmptoolkit_ringing_selected"
        const val KNOWN: String = "kmptoolkit_ringing_known"
        const val PADDING_DP: Int = 24
        const val GAP_DP: Int = 16
        const val BUTTON_DP: Int = 64
        const val CLOCK_SP: Float = 64f
        const val LOW_WINDOW_DP: Int = 480
        val SETTLE: Duration = 500.milliseconds

        /** Above this relative luminance black reads better than white. */
        const val LIGHT: Float = 0.179f
    }
}
