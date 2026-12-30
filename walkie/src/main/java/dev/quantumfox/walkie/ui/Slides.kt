package dev.quantumfox.walkie.ui

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import androidx.core.view.children
import androidx.core.view.isVisible
import dev.quantumfox.walkie.R
import kotlin.math.abs

/** What a finger that moves over a page means by it. */
internal object Slide {
    /** Null as long as it cannot be told. A thumb moves in an arc, so this needs not be straight. */
    fun sideways(dx: Float, dy: Float, slop: Int): Boolean? = when {
        abs(dx) > slop && abs(dx) > 1.5f * abs(dy) -> true
        abs(dx) > slop || abs(dy) > slop -> false
        else -> null
    }

    /** Whether it turned the page, once it is lifted. [speed] is a second's, and [quick] what counts as a flick. */
    fun lands(dx: Float, speed: Float, width: Int, quick: Float) = when {
        dx == 0f -> false
        abs(speed) >= quick -> speed < 0 == dx < 0
        else -> abs(dx) > width / 3f
    }
}

/** What is left of the way, once the thumb is lifted. */
internal const val SLIDE_MS = 180L

/** Where the pages lie, that a thumb can slide from one to the next. What moves then is up to the screen. */
internal class Slides(context: Context, attrs: AttributeSet?) : FrameLayout(context, attrs) {
    /** Whether there is a page to go to: 1 on, -1 back. */
    var can: (Int) -> Boolean = { false }
    var begins: () -> Unit = {}
    var moved: (Float) -> Unit = {}
    /** Lifted: go on (1), back (-1) or stay (0). */
    var ends: (Int) -> Unit = {}

    /** The way a finger goes that has moved by [dx]: the next page comes in from where the next tab is. */
    fun way(dx: Float) = if (dx < 0 == (layoutDirection == LAYOUT_DIRECTION_LTR)) 1 else -1

    private val slop = ViewConfiguration.get(context).scaledPagingTouchSlop
    private val quick = 400 * resources.displayMetrics.density
    private var speed: VelocityTracker? = null
    private var x = 0f
    private var y = 0f
    /** From here on it moves, so that it does not jump by what it took to tell. */
    private var from = 0f
    private var watching = false
    private var sliding = false

    override fun onInterceptTouchEvent(event: MotionEvent) = follow(event) && sliding

    // What nothing on the page takes comes straight here.
    @SuppressLint("ClickableViewAccessibility") // There is nothing to click.
    override fun onTouchEvent(event: MotionEvent): Boolean = follow(event)

    /** False once this finger means something else. */
    private fun follow(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> if (!watching || event.eventTime != since) {
                if (sliding) finish(0)
                since = event.eventTime
                x = event.x; y = event.y
                begins()
                watching = (can(1) || can(-1)) && taken(this, event.x, event.y) != true
                speed?.recycle()
                speed = if (watching) VelocityTracker.obtain() else null
            }
            MotionEvent.ACTION_POINTER_DOWN -> finish(0)
        }
        if (!watching) return false
        speed?.addMovement(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                // Held still at first, it has opened a question, which now lies in front.
                if (!hasWindowFocus()) { finish(0); return false }
                if (!sliding) when (Slide.sideways(event.x - x, event.y - y, slop)) {
                    null -> return true
                    false -> { finish(0); return false }
                    true -> {
                        if (!can(way(event.x - x))) { finish(0); return false }
                        sliding = true
                        from = x + if (event.x < x) -slop else slop
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                moved(reach(event))
            }
            MotionEvent.ACTION_UP -> {
                speed?.computeCurrentVelocity(1_000)
                val dx = reach(event)
                finish(if (sliding && Slide.lands(dx, speed?.xVelocity ?: 0f, width, quick)) way(dx) else 0)
            }
            MotionEvent.ACTION_CANCEL -> finish(0)
        }
        return true
    }
    private var since = 0L

    /** Not past where there is no page. */
    private fun reach(event: MotionEvent) = (event.x - from).let { dx -> if (dx == 0f || can(way(dx))) dx else 0f }

    private fun finish(way: Int) {
        val slid = sliding
        sliding = false
        watching = false
        speed?.recycle()
        speed = null
        if (slid) ends(if (way != 0 && can(way)) way else 0)
    }

    /** By something that moves or turns sideways itself, by writing, or by a button that is held to talk, from which a thumb may drift. Null if nothing there takes a touch: only then what lies under it counts. */
    private fun taken(on: ViewGroup, x: Float, y: Float): Boolean? {
        for (view in on.children.toList().asReversed()) {
            val (inX, inY) = x + on.scrollX - view.left to y + on.scrollY - view.top
            if (!view.isVisible || inX < 0 || inY < 0 || inX >= view.width || inY >= view.height) continue
            if (view is HorizontalScrollView && view.scrolls || view is EditText || view is QualityDial && !view.locked || view.getTag(R.id.wk_held) != null) return true
            if (view is ViewGroup) taken(view, inX, inY)?.let { return it }
            if (view.isClickable) return false
        }
        return null
    }

    private val View.scrolls get() = canScrollHorizontally(1) || canScrollHorizontally(-1)
}
