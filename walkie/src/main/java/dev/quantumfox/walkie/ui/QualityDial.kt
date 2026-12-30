package dev.quantumfox.walkie.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.core.Quality
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * A gauge that is also a knob: one arc for each [Quality], lit up to the one in use, and a
 * needle. Tap an arc or drag round to it.
 */
class QualityDial(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    /** Called once the finger is off, not at everything it passes. */
    var onChosen: (Quality) -> Unit = {}

    /** Follows the channel, except while a finger is on it. */
    var quality = Quality.STANDARD
        set(value) { if (field != value) { field = value; if (!turning) point(value) } }

    /** It is only to be seen, and does not turn. */
    var locked = false
        set(value) { if (field != value) { field = value; isEnabled = !value; alpha = if (value) .45f else 1f } }

    private var pointed = Quality.STANDARD
    private var needle = Quality.STANDARD.ordinal.toFloat()
    private var turning = false
    private var downX = 0f
    private var downY = 0f
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var moving: ValueAnimator? = null

    private val dp = resources.displayMetrics.density
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val hand = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; color = context.getColor(R.color.wk_text) }
    private val colors = resources.getIntArray(R.array.wk_dial)
    private val names = resources.getIntArray(R.array.wk_dial_names)
    private val unlit = context.getColor(R.color.wk_unlit)

    /** For the name of [quality], beside this. */
    fun nameColor(quality: Quality) = names[quality.ordinal]

    private val box = RectF()

    init { isFocusable = true }

    private fun point(to: Quality) {
        if (to == pointed && moving == null) return
        pointed = to
        moving?.cancel()
        moving = ValueAnimator.ofFloat(needle, to.ordinal.toFloat()).apply {
            duration = 180
            addUpdateListener { needle = it.animatedValue as Float; invalidate() }
            start()
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height * .56f
        val thick = 8 * dp
        val r = min(cx, cy) - thick
        box.set(cx - r, cy - r, cx + r, cy + r)
        val each = SWEEP / COUNT
        for (i in 0 until COUNT) {
            val lit = i <= pointed.ordinal
            val from = START + each * i + GAP / 2
            if (lit) {
                arc.strokeWidth = thick * 2
                arc.color = Spectrum.fade(colors[i], .18f)
                canvas.drawArc(box, from, each - GAP, false, arc)
            }
            arc.strokeWidth = thick
            arc.color = if (lit) colors[i] else unlit
            canvas.drawArc(box, from, each - GAP, false, arc)
        }
        val angle = (START + each * (needle + .5f)) * PI.toFloat() / 180
        hand.strokeWidth = 3 * dp
        val tip = r - thick * 1.3f
        canvas.drawLine(cx, cy, cx + cos(angle) * tip, cy + sin(angle) * tip, hand)
        canvas.drawCircle(cx, cy, 5 * dp, hand)
    }

    /** The page scrolls from here too, so it turns only for a tap, or once the finger goes sideways. */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (locked) return false
        val across = abs(event.x - downX)
        val along = abs(event.y - downY)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = event.x; downY = event.y }
            MotionEvent.ACTION_MOVE -> {
                if (!turning && across > slop && across > along) {
                    turning = true
                    parent.requestDisallowInterceptTouchEvent(true)
                }
                if (turning) turnTo(event)
            }
            MotionEvent.ACTION_UP -> if (turning || hypot(across, along) <= slop) {
                turnTo(event)
                turning = false
                performClick()
                choose(pointed)
            }
            MotionEvent.ACTION_CANCEL -> { turning = false; point(quality) }
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    private fun turnTo(event: MotionEvent) {
        val x = event.x - width / 2f
        val y = event.y - height * .56f
        // So near the middle, a hair to one side would be another setting.
        if (hypot(x, y) < HUB * dp) return
        val degrees = Math.toDegrees(atan2(y, x).toDouble()).toFloat()
        // Measured from the bottom, so that the gap there is where the ends are.
        val along = (degrees - 90 + 360) % 360 - (START - 90)
        val at = Quality.entries[(along / SWEEP * COUNT).toInt().coerceIn(0, COUNT - 1)]
        if (at != pointed) { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); point(at) }
    }

    private fun choose(new: Quality) {
        if (new == quality) return
        quality = new
        onChosen(new)
    }

    // To a screen reader it is a slider.
    override fun getAccessibilityClassName(): CharSequence = "android.widget.SeekBar"

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (locked) return
        if (quality.ordinal < COUNT - 1) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        if (quality.ordinal > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (locked) return super.performAccessibilityAction(action, arguments)
        val by = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> 1
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -1
            else -> return super.performAccessibilityAction(action, arguments)
        }
        choose(Quality.entries.getOrNull(quality.ordinal + by) ?: return false)
        return true
    }

    companion object {
        private val COUNT = Quality.entries.size
        private const val START = 160f
        private const val SWEEP = 220f
        private const val GAP = 16f
        private const val HUB = 18f
    }
}
