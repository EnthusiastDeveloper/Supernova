package com.supernova.launcher.ui

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.math.min

// Return stacks to the first widget (a setting): a stack swiped away from its
// first widget goes back to it as the screen turns off, or once it has gone
// a while without a touch. In view, it slides back; out of sight, or as the
// home screen comes back, it is put back at once. Stacks with auto-rotate
// move by themselves, and are left alone (smart rotate only acts as music
// starts, so its stacks still go back). The wait is only timed while the
// home screen is started; coming back catches up.
internal class WidgetStackReturns(
    // The stacks with a view, by item id.
    private val stacks: () -> Map<String, WidgetStackView>,
    private val setting: () -> WidgetStackReturn,
    // Whether a stack rotates by itself (auto-rotate).
    private val rotates: (String) -> Boolean
) {
    private val handler = Handler(Looper.getMainLooper())
    // When each stack was last touched (elapsed real time: sleep counts).
    private val lastUsed = HashMap<String, Long>()
    private val tick = Runnable { check(slide = true) }
    private var started = false
    // A check under way: the stacks it sends back report it as use.
    private var checking = false
    private val rect = Rect()

    fun start() {
        started = true
        check(slide = false)
    }

    fun stop() {
        started = false
        handler.removeCallbacks(tick)
    }

    // A finger on the stack, or a widget brought into view by hand.
    fun used(itemId: String) {
        lastUsed[itemId] = SystemClock.elapsedRealtime()
        if (started && !checking) check(slide = true)
    }

    // The screen turned off: with that setting, back to the first widget
    // before the next unlock shows the stack.
    fun screenOff() {
        if (setting() == WidgetStackReturn.SCREEN_OFF) away().forEach { (_, stack) -> stack.show(0) }
    }

    // The ones whose wait is over go back; the next check is when the
    // soonest of the others' ends.
    fun check(slide: Boolean) {
        handler.removeCallbacks(tick)
        val waitMs = setting().minutes * MS_PER_MIN
        if (waitMs <= 0) return
        val now = SystemClock.elapsedRealtime()
        val views = stacks()
        lastUsed.keys.retainAll(views.keys)
        var next = Long.MAX_VALUE
        checking = true
        away().forEach { (id, stack) ->
            val idle = now - lastUsed.getOrPut(id) { now }
            when {
                idle < waitMs -> next = min(next, waitMs - idle)
                slide && inView(stack) -> stack.step(-1, to = 0)
                else -> stack.show(0)
            }
        }
        checking = false
        if (started && next != Long.MAX_VALUE) handler.postDelayed(tick, next)
    }

    // Stacks off their first widget, with no finger on them, that don't
    // auto-rotate.
    private fun away(): List<Pair<String, WidgetStackView>> = stacks().entries
        .filter { (id, stack) -> stack.count > 1 && stack.shown != 0 && !stack.swiping && !rotates(id) }
        .map { it.key to it.value }

    private fun inView(stack: WidgetStackView): Boolean = stack.isShown && stack.getGlobalVisibleRect(rect)

    private companion object {
        const val MS_PER_MIN = 60_000L
    }
}
