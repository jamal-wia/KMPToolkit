package io.github.jamal_wia.kmptoolkit.systembars

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.activity.ActivityAccess
import io.github.jamal_wia.kmptoolkit.activity.ActivitySubscription
import io.github.jamal_wia.kmptoolkit.activity.createActivityAccess
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController

/**
 * `AndroidScreenWakeLockController` KDoc: "A window that refuses a write does not affect the others: the pass goes on,
 * nothing is thrown, and a refused release is retried when that window resumes", with several controllers counting as
 * one owner per window. Seeded random lifecycles over three controllers and up to three resumed windows that refuse
 * writes at random. A refusing window still mutates its attributes (as `Window.addFlags` does before it dispatches), so
 * every resumed window must carry the flag exactly while some controller holds.
 */
@RunWith(AndroidJUnit4::class)
class WakeLockRefusalFuzzQBreakerR7Test {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private val looper = shadowOf(Looper.getMainLooper())

    private class CountingAccess(private val real: ActivityAccess) : ActivityAccess by real {
        var live: Int = 0
        override fun addOnActivityResumedListener(listener: (Activity) -> Unit): ActivitySubscription {
            live++
            val subscription: ActivitySubscription = real.addOnActivityResumedListener(listener)
            var cancelled = false
            return object : ActivitySubscription {
                override fun cancel() {
                    if (!cancelled) { cancelled = true; live-- }
                    subscription.cancel()
                }
            }
        }
    }

    private fun Activity.keepsOn(): Boolean =
        (window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0

    @Test
    fun `random refusals never throw and never leave a resumed window out of step with the holds`() {
        var refusals = 0
        for (seed in 1..400) {
            val random = Random(seed)
            val real: ActivityAccess = createActivityAccess(application)
            val access = CountingAccess(real)
            val built: MutableList<ActivityController<RefusingWriteActivity>> = mutableListOf()
            val resumed: MutableList<ActivityController<RefusingWriteActivity>> = mutableListOf()
            val paused: MutableList<ActivityController<RefusingWriteActivity>> = mutableListOf()
            val controllers: List<ScreenWakeLockController> = List(3) { createScreenWakeLockController(access) }
            val holds = BooleanArray(3)
            val log = StringBuilder()
            try {
                fun fresh() {
                    val next = Robolectric.buildActivity(RefusingWriteActivity::class.java).also { built += it }
                    next.create().start().resume()
                    resumed += next
                }
                fresh()
                repeat(50) { step ->
                    when (random.nextInt(10)) {
                        0, 1 -> { val i = random.nextInt(3); holds[i] = true; controllers[i].setKeepScreenOn(true); log.append("hold$i ") }
                        2, 3 -> { val i = random.nextInt(3); holds[i] = false; controllers[i].setKeepScreenOn(false); log.append("free$i ") }
                        4 -> if (resumed.size < 3) { fresh(); log.append("new ") }
                        5 -> if (resumed.isNotEmpty()) {
                            val victim = resumed.random(random); victim.pause(); resumed -= victim; paused += victim; log.append("pause ")
                        }
                        6 -> if (paused.isNotEmpty() && resumed.size < 3) {
                            val back = paused.random(random); back.resume(); paused -= back; resumed += back; log.append("resume ")
                        }
                        7 -> if (paused.isNotEmpty()) {
                            val gone = paused.random(random); gone.stop().destroy(); paused -= gone; log.append("destroy ")
                        }
                        else -> {
                            val all = resumed + paused
                            if (all.isNotEmpty()) {
                                val target = all.random(random).get()
                                target.failWrites = !target.failWrites
                                log.append("toggleRefuse ")
                            }
                        }
                    }
                    looper.idle()
                    val any: Boolean = holds.any { it }
                    for (window in resumed) {
                        assertEquals(any, window.get().keepsOn(), "seed $seed step $step ($log): resumed window flag != any hold")
                    }
                }
                // Refusals end, every surviving window resumes once more.
                val survivors = resumed + paused
                survivors.forEach { it.get().failWrites = false }
                resumed.toList().forEach { it.pause(); looper.idle() }
                for (window in survivors) {
                    window.resume(); looper.idle()
                    assertEquals(holds.any { it }, window.get().keepsOn(), "seed $seed ($log): after the tour")
                    window.pause()
                }
                assertEquals(holds.count { it }, access.live, "seed $seed ($log): subscriptions != holding controllers")
                holds.indices.forEach { controllers[it].setKeepScreenOn(false) }
                looper.idle()
                for (window in survivors) {
                    window.resume(); looper.idle()
                    assertTrue(!window.get().keepsOn(), "seed $seed ($log): flag after all released")
                    window.pause()
                }
                assertEquals(0, access.live, "seed $seed ($log): subscription left after all released and every window back")
                refusals += survivors.sumOf { it.get().refusals }
            } finally {
                real.release()
                built.forEach { runCatching { it.close() } }
            }
        }
        assertTrue(refusals > 100, "control: refusals were reached ($refusals)")
    }
}
