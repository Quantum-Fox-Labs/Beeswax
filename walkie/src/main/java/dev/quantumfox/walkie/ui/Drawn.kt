package dev.quantumfox.walkie.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.ViewOutlineProvider
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.content.ContextCompat
import dev.quantumfox.walkie.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** The page, with faint gold honeycomb in two of its corners, going out towards the middle. */
internal class Honeycomb(context: Context) : Drawable() {
    private val page = context.getColor(R.color.wk_page)
    private val gold = context.getColor(R.color.wk_gold_edge)
    private val dp = context.resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * dp }
    private val cell = Path()

    override fun draw(canvas: Canvas) {
        canvas.drawColor(page)
        val side = 26 * dp
        val reach = min(bounds.width(), bounds.height()) * .62f
        val across = side * sqrt(3f)
        var row = 0
        var y = 0f
        while (y < bounds.height() + side) {
            var x = if (row % 2 == 0) 0f else across / 2
            while (x < bounds.width() + across) {
                val near = min(hypot(bounds.width() - x, y), hypot(x, bounds.height() - y))
                val strength = 1 - near / reach
                if (strength > 0) {
                    cell.rewind()
                    for (corner in 0..5) {
                        val angle = Math.PI / 3 * corner + Math.PI / 6
                        val (cx, cy) = x + side * cos(angle).toFloat() to y + side * sin(angle).toFloat()
                        if (corner == 0) cell.moveTo(cx, cy) else cell.lineTo(cx, cy)
                    }
                    cell.close()
                    line.color = Spectrum.fade(gold, .34f * strength)
                    canvas.drawPath(cell, line)
                }
                x += across
            }
            y += side * 1.5f
            row++
        }
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(filter: ColorFilter?) = Unit
    @Deprecated("Still asked for by Android")
    override fun getOpacity() = PixelFormat.OPAQUE
}

/** The sound of a voice note as bars, gold as far as it has been played. */
internal class Wave(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var bars = FloatArray(0)
        set(value) { if (field !== value) { field = value; invalidate() } }
    var part = 0f
        set(value) { if (field != value) { field = value; invalidate() } }
    /** On a bubble of one's own, which is gold itself: what everything on it is drawn with. Null: the usual colours. */
    var ink: Int? = null
        set(value) {
            if (field == value) return
            field = value
            played.color = value ?: context.getColor(R.color.wk_gold)
            rest.color = value?.let { Spectrum.fade(it, .45f) } ?: context.getColor(R.color.wk_text_quiet)
            invalidate()
        }
    private val played = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.wk_gold); strokeCap = Paint.Cap.ROUND }
    private val rest = Paint(played).apply { color = context.getColor(R.color.wk_text_quiet) }

    override fun onDraw(canvas: Canvas) {
        val step = width / BARS.toFloat()
        val wide = step * .5f
        for (bar in 0 until BARS) {
            val paint = if (bar < part * BARS) played else rest
            paint.strokeWidth = wide
            val tall = (height - wide) * (bars.getOrElse(bar) { 0f }.coerceIn(0f, 1f)) / 2
            val x = step * (bar + .5f)
            canvas.drawLine(x, height / 2f - tall, x, height / 2f + tall + .1f, paint)
        }
    }

    companion object { const val BARS = 32 }
}

/**
 * The bubble [plain] with light around it, green, or gold for one's own. It reaches beyond the bubble, so nothing over that may clip.
 * The light comes and goes slowly, and stands still where the person has turned animations off. Out of sight nothing is drawn.
 */
private class Glow(context: Context, val plain: Int, mine: Boolean) : Drawable() {
    private val bubble = ContextCompat.getDrawable(context, plain)!!
    private val color = context.getColor(if (mine) R.color.wk_gold else R.color.wk_good)
    private val dp = context.resources.displayMetrics.density
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val shape = Path()
    /** Those of the bubble: one corner is nearly square, on the side of whoever sent it. */
    private val corners = FloatArray(8) { (if (it / 2 == (if (mine) 2 else 3)) 5 else 18) * dp }
    private val animate = ValueAnimator.areAnimatorsEnabled()
    private val next = Runnable { invalidateSelf() }

    override fun onBoundsChange(bounds: Rect) {
        bubble.bounds = bounds
        shape.rewind()
        shape.addRoundRect(RectF(bounds), corners, Path.Direction.CW)
    }

    override fun draw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val strength = if (animate) .8f + .2f * sin(now % BREATH_MS * 2 * PI / BREATH_MS).toFloat() else .9f
        // Wider and fainter, one over the other, as in [GlowBar].
        stroke.color = Spectrum.fade(color, .08f * strength)
        for (n in 1..6) {
            stroke.strokeWidth = n * 2.5f * dp
            canvas.drawPath(shape, stroke)
        }
        bubble.draw(canvas)
        stroke.color = color
        stroke.strokeWidth = 1.5f * dp
        canvas.drawPath(shape, stroke)
        if (animate) { unscheduleSelf(next); scheduleSelf(next, now + 66) }
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(filter: ColorFilter?) = Unit
    @Deprecated("Still asked for by Android")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    private companion object { const val BREATH_MS = 2_800L }
}

/** Gives it the bubble [plain], lit. Setting that alone puts the light out. */
internal fun View.glow(plain: Int, mine: Boolean) { if ((background as? Glow)?.plain != plain) background = Glow(context, plain, mine) }

/** The card about privacy in the settings: gold going out to one side, with a faint light around it. That reaches beyond it, so nothing over it may clip. */
internal class GoldCard(context: Context) : Drawable() {
    private val from = context.getColor(R.color.wk_gold_deep)
    private val to = context.getColor(R.color.wk_card)
    private val edge = context.getColor(R.color.wk_gold_edge)
    private val dp = context.resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val box = RectF()

    override fun onBoundsChange(bounds: Rect) {
        box.set(bounds)
        box.inset(dp / 2, dp / 2)
        fill.shader = LinearGradient(box.left, box.top, box.left + box.width() * .7f, box.top + box.height() * .3f, from, to, Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        val round = 24 * dp
        // Wider and fainter, one over the other, as in [GlowBar].
        stroke.color = Spectrum.fade(edge, .035f)
        for (n in 1..8) {
            stroke.strokeWidth = n * 3 * dp
            canvas.drawRoundRect(box, round, round, stroke)
        }
        canvas.drawRoundRect(box, round, round, fill)
        stroke.color = edge
        stroke.strokeWidth = dp
        canvas.drawRoundRect(box, round, round, stroke)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(filter: ColorFilter?) = Unit
    @Deprecated("Still asked for by Android")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** The logo, going out into the dark page around it. On a light page it is cut out with round corners instead, as on the first page. */
class SoftLogo(context: Context, attrs: AttributeSet? = null) : AppCompatImageView(context, attrs) {
    private val soft = !resources.getBoolean(R.bool.wk_light)
    private val out = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }

    init { if (!soft) { setBackgroundResource(R.drawable.wk_panel); clipToOutline = true } }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == 0 || h == 0) return
        out.shader = RadialGradient(0f, 0f, 1f, intArrayOf(Color.BLACK, Color.BLACK, Color.TRANSPARENT), floatArrayOf(0f, .7f, 1f), Shader.TileMode.CLAMP)
            .apply { setLocalMatrix(Matrix().apply { setScale(w / 2f, h / 2f); postTranslate(w / 2f, h / 2f) }) }
    }

    override fun onDraw(canvas: Canvas) {
        if (!soft) return super.onDraw(canvas)
        val layer = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), out)
        canvas.restoreToCount(layer)
    }
}

/** Cut round. */
internal fun View.round() {
    outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) = outline.setOval(0, 0, view.width, view.height)
    }
    clipToOutline = true
}
