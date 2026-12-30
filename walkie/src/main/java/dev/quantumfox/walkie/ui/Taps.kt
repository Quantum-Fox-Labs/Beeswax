package dev.quantumfox.walkie.ui

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration

/**
 * Tells two quick taps from one. After the first it waits, no longer than Android does, whether another comes: only then
 * is it known that it was one. Whatever does not come from a finger, a screen reader or a keyboard, does not wait.
 *
 * It goes by when the finger was there. Android says that something was tapped only a moment later, and on a busy phone
 * after the finger has come down again.
 */
internal class Taps(private val waitMs: Long, private val later: (Runnable, Long) -> Unit, private val drop: (Runnable) -> Unit) {

    private class Press(val who: String, val down: Long) { var up: Long? = null }

    /** Those of which it has not been said yet that they were taps, oldest first. */
    private val presses = ArrayDeque<Press>()
    /** The last tap, while there may be a second, and what it does if there is none. */
    private var first: Press? = null
    private var waiting: Runnable? = null

    /** A finger comes down on [who]. A tap on somebody else before that is forgotten: this is the one that was meant. */
    fun down(who: String, at: Long) {
        // It slid off before it was lifted, so nothing was tapped.
        presses.removeAll { press -> press.up?.let { at - it > LOST_MS } ?: true }
        drop()
        presses += Press(who, at)
    }

    private fun drop() { waiting?.let(drop); waiting = null }

    /** Something else has begun. */
    fun forget() { drop(); first = null }

    fun up(at: Long) { presses.lastOrNull()?.up = at }

    /** It was no tap after all, but scrolls. */
    fun cancelled() { presses.removeLastOrNull() }

    fun tapped(who: String, once: () -> Unit, twice: () -> Unit) {
        val press = presses.firstOrNull { it.up != null } ?: run { forget(); return once() }
        presses.remove(press)
        val before = first?.takeIf { it.who == who && press.down - (it.up ?: 0) <= waitMs }
        first = null
        if (before != null) return twice()
        first = press
        // The finger is down again already, and what comes of that decides.
        if (presses.isNotEmpty()) return
        val one = Runnable { waiting = null; first = null; once() }
        waiting = one
        later(one, waitMs)
    }

    /** [view] is somewhere on the row of [who]. */
    @SuppressLint("ClickableViewAccessibility") // It only looks on, and the click stays the view's own.
    fun on(view: View, who: String, once: () -> Unit, twice: () -> Unit) {
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> down(who, event.eventTime)
                MotionEvent.ACTION_UP -> up(event.eventTime)
                MotionEvent.ACTION_CANCEL -> cancelled()
            }
            false
        }
        // By then another tab may have been opened, or a question asked, and nothing is to open over that.
        view.setOnClickListener { tapped(who, { if (view.isShown && view.hasWindowFocus()) once() }, twice) }
    }

    companion object {
        private const val LOST_MS = 1_000L

        /** For the rows on [root]. */
        fun on(root: View) = Taps(ViewConfiguration.getDoubleTapTimeout().toLong(), { what, ms -> root.postDelayed(what, ms) }, { root.removeCallbacks(it) })
    }
}
