package dev.quantumfox.walkie.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils
import dev.quantumfox.walkie.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The look of the walkie-talkie: the gold of its logo for an open line, red for this phone
 * speaking and green for the other one.
 */
internal object Spectrum {
    val RED = Color.parseColor("#FF3B1F")
    val EMBER = Color.parseColor("#FF8A3D")
    val DEEP_RED = Color.parseColor("#B81D12")
    val GOLD = Color.parseColor("#FFC21A")
    val AMBER = Color.parseColor("#FF9D00")
    val BRONZE = Color.parseColor("#A86A00")
    val PALE = Color.parseColor("#FFE9A8")
    val GREEN = Color.parseColor("#35E07A")
    val DEEP_GREEN = Color.parseColor("#12874A")
    val MINT = Color.parseColor("#B5FFD2")
    val OFF = Color.parseColor("#3D3D3D")
    val DISC = Color.parseColor("#0E0E0E")

    val ALL = intArrayOf(GOLD, AMBER, BRONZE, GOLD, PALE, GOLD, BRONZE, AMBER, GOLD)
    val TALKING = intArrayOf(RED, EMBER, RED, DEEP_RED, RED)
    val HEARING = intArrayOf(GREEN, DEEP_GREEN, GREEN, MINT, GREEN)

    fun fade(color: Int, alpha: Float) =
        ColorUtils.setAlphaComponent(color, (alpha.coerceIn(0f, 1f) * 255).toInt())
}

/** Colours running round a circle, which can be turned. */
private class Sweep(private val colors: IntArray, private val cx: Float, private val cy: Float) {
    private val shader = SweepGradient(cx, cy, colors, null)
    private val matrix = Matrix()

    /** An arc from [start], with the first colour lying at [seam] degrees. */
    fun draw(canvas: Canvas, paint: Paint, box: RectF, start: Float, length: Float, seam: Float) {
        matrix.setRotate(seam % 360f, cx, cy)
        shader.setLocalMatrix(matrix)
        paint.shader = shader
        paint.color = Color.BLACK
        canvas.drawArc(box, start, length, false, paint)
        paint.shader = null
        // Some graphics chips pick a wrong colour in the hairline where the sweep closes on
        // itself, so that spot is painted over with the colour that belongs there.
        val into = (((seam - start) % 360f) + 360f) % 360f
        if (length >= 360f || into in 1f..(length - 1f)) {
            val cap = paint.strokeCap
            paint.strokeCap = Paint.Cap.BUTT
            paint.color = colors[0]
            // At least four pixels wide, however small the ring.
            val wide = maxOf(1.4f, Math.toDegrees(4.0 / (box.width() / 2)).toFloat())
            canvas.drawArc(box, seam % 360f - wide / 2, wide, false, paint)
            paint.strokeCap = cap
        }
    }
}

private fun colorsOf(mode: RingMode) = when (mode) {
    RingMode.TALKING -> Spectrum.TALKING
    RingMode.HEARING -> Spectrum.HEARING
    else -> Spectrum.ALL
}

enum class RingMode { OFF, SEARCHING, READY, TALKING, HEARING }

/**
 * Something that moves while it can be seen. At most thirty frames a second, which is
 * smooth enough for slow light, and none at all when the person has turned animations off.
 */
abstract class LivingView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    protected val dp = resources.displayMetrics.density
    protected open val moving: Boolean get() = true
    /** Milliseconds between pictures. */
    protected open val pace: Long get() = 33
    private val animate = ValueAnimator.areAnimatorsEnabled()

    /** Seconds, or a fixed moment when animations are off. */
    protected val time: Float get() = if (animate) (SystemClock.uptimeMillis() % 3_600_000) / 1000f else 0.35f

    protected abstract fun paint(canvas: Canvas)

    final override fun onDraw(canvas: Canvas) {
        paint(canvas)
        if (animate && moving) postInvalidateDelayed(pace)
    }
}

/** The big ring you hold to talk. */
class TalkRing(context: Context, attrs: AttributeSet? = null) : LivingView(context, attrs) {

    var mode = RingMode.OFF
        set(value) { if (field != value) { field = value; calm = 0f; rebuild(); invalidate() } }

    /** How loud it is now, 0 to 1. */
    var level = 0f

    /** How much of the minute is used up, 0 to 1. Only shown while talking. */
    var used = 0f

    var held = false
        set(value) { field = value; invalidate() }

    override val moving get() = mode != RingMode.OFF
    // An open line may be on show for hours, and turns too slowly to need more.
    override val pace get() = if (mode == RingMode.READY) 66L else 33L

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()
    private var sweep: Sweep? = null
    private var calm = 0f

    private val tint get() = when (mode) {
        RingMode.OFF -> Spectrum.OFF
        RingMode.SEARCHING, RingMode.READY -> Spectrum.GOLD
        RingMode.TALKING -> Spectrum.RED
        RingMode.HEARING -> Spectrum.GREEN
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = rebuild()

    private fun rebuild() {
        if (width == 0) return
        val cx = width / 2f
        val cy = height / 2f
        sweep = Sweep(colorsOf(mode), cx, cy)
        glow.shader = RadialGradient(
            cx, cy, min(cx, cy),
            intArrayOf(Spectrum.fade(tint, .55f), Spectrum.fade(tint, .30f), Spectrum.fade(tint, 0f)),
            floatArrayOf(.45f, .66f, .96f), Shader.TileMode.CLAMP,
        )
    }

    override fun paint(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val most = min(cx, cy)
        val t = time
        // Up at once and down slowly, as the needle of a meter does: speech is full of gaps
        // too short to see.
        calm += (level - calm) * (if (level > calm) .7f else .09f)
        val loud = calm.coerceIn(0f, 1f)
        val speaking = mode == RingMode.TALKING || mode == RingMode.HEARING
        val r = most * (if (held) .60f else .62f)
        val thick = most * .085f

        // Light behind the ring: breathing when idle, following the voice when not.
        if (mode != RingMode.OFF) {
            val breath = .5f + .5f * sin(t * 1.4f)
            glow.alpha = when {
                speaking -> (120 + 135 * loud).toInt()
                mode == RingMode.READY -> (80 + 50 * breath).toInt()
                else -> 45
            }
            canvas.drawCircle(cx, cy, most * .98f, glow)
        }

        // Ripples: away from here while talking, towards here while listening.
        if (speaking) {
            stroke.shader = null
            for (i in 0 until 3) {
                val step = (t * .75f + i / 3f) % 1f
                val along = if (mode == RingMode.TALKING) step else 1f - step
                stroke.strokeWidth = 2f * dp
                stroke.color = Spectrum.fade(tint, (1f - along) * (.25f + .65f * loud))
                canvas.drawCircle(cx, cy, r + thick / 2 + (most - r - thick) * along, stroke)
            }
        }

        fill.color = Spectrum.DISC
        canvas.drawCircle(cx, cy, r, fill)

        // The voice itself, as a rim of light inside the ring.
        if (speaking) {
            stroke.strokeWidth = 2.5f * dp
            val bars = 72
            for (i in 0 until bars) {
                val a = 2 * PI.toFloat() * i / bars
                val wave = .5f + .5f * sin(a * 5 + t * 7f) * cos(a * 3 - t * 4.3f)
                val length = most * (.02f + .12f * loud * wave)
                val from = r - thick * .5f - 5 * dp
                stroke.color = Spectrum.fade(tint, .35f + .65f * wave)
                canvas.drawLine(
                    cx + cos(a) * from, cy + sin(a) * from,
                    cx + cos(a) * (from - length), cy + sin(a) * (from - length), stroke,
                )
            }
        }

        box.set(cx - r, cy - r, cx + r, cy + r)
        stroke.strokeWidth = thick
        stroke.shader = null
        when (mode) {
            RingMode.OFF -> { stroke.color = Spectrum.OFF; canvas.drawCircle(cx, cy, r, stroke) }
            RingMode.SEARCHING -> {
                stroke.color = Spectrum.fade(Spectrum.OFF, .6f)
                canvas.drawCircle(cx, cy, r, stroke)
                sweep?.draw(canvas, stroke, box, t * 150f % 360f, 70f, t * 150f - 160f)
            }
            RingMode.TALKING -> {
                stroke.color = Spectrum.fade(Spectrum.RED, .22f)
                canvas.drawCircle(cx, cy, r, stroke)
                sweep?.draw(canvas, stroke, box, -90f, 360f * (1f - used.coerceIn(0f, 1f)), t * 60f - 160f)
            }
            else -> sweep?.draw(canvas, stroke, box, 0f, 360f, t * (if (speaking) 60f else 14f) - 160f)
        }

        // Thin bright edges, as on metal.
        stroke.strokeWidth = 1.2f * dp
        stroke.color = Spectrum.fade(Color.WHITE, if (mode == RingMode.OFF) .10f else .38f)
        canvas.drawCircle(cx, cy, r + thick / 2, stroke)
        stroke.color = Spectrum.fade(Color.WHITE, if (mode == RingMode.OFF) .06f else .20f)
        canvas.drawCircle(cx, cy, r - thick / 2, stroke)
    }
}

/**
 * A person, round: their picture, or their initial when there is none. A coloured ring runs
 * round it while one of the two is speaking, and a dot, or a small drawing in its place, says whether they are there.
 */
class ContactRing(context: Context, attrs: AttributeSet? = null) : LivingView(context, attrs) {
    var mode = RingMode.OFF
        set(value) { if (field != value) { field = value; sweep = null; invalidate() } }
    var initial = ""
        set(value) { if (field != value) { field = value; invalidate() } }
    var picture: Bitmap? = null
        set(value) {
            if (field === value) return
            field = value
            shader = value?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            invalidate()
        }
    /** Green for there, grey for not there, null for no dot. */
    var there: Boolean? = null
        set(value) { if (field != value) { field = value; invalidate() } }
    /** Drawn where the dot would be and in its colours, to tell a person from a group. Null for the dot. */
    var badge: Badge? = null
        set(value) {
            if (field == value) return
            field = value
            sign = value?.let { context.getDrawable(it.drawing)?.mutate() }
            invalidate()
        }
    private var sign: Drawable? = null

    enum class Badge(val drawing: Int, val size: Float) {
        PERSON(R.drawable.wk_ic_person, 17f),
        // The one that stands for groups everywhere in Messages.
        GROUP(R.drawable.wk_ic_people, 18f),
    }

    private val speaking get() = mode == RingMode.TALKING || mode == RingMode.HEARING
    override val moving get() = speaking

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val box = RectF()
    private val fit = Matrix()
    private var shader: BitmapShader? = null
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        color = Color.WHITE
    }
    private var sweep: Sweep? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { sweep = null }

    override fun paint(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(cx, cy) - 2 * dp
        val inner = r - 3 * dp
        val image = picture
        if (image != null) {
            val scale = inner * 2 / min(image.width, image.height)
            fit.setScale(scale, scale)
            fit.postTranslate(cx - image.width * scale / 2, cy - image.height * scale / 2)
            shader?.setLocalMatrix(fit)
            fill.shader = shader
            canvas.drawCircle(cx, cy, inner, fill)
            fill.shader = null
        } else {
            fill.color = FACE
            canvas.drawCircle(cx, cy, inner, fill)
            text.textSize = inner * .95f
            canvas.drawText(initial, cx, cy - (text.ascent() + text.descent()) / 2, text)
        }
        box.set(cx - r, cy - r, cx + r, cy + r)
        stroke.strokeWidth = 3 * dp
        if (speaking) {
            val colors = sweep ?: Sweep(colorsOf(mode), cx, cy).also { sweep = it }
            colors.draw(canvas, stroke, box, 0f, 360f, time * 150f - 160f)
        }
        there?.let {
            val color = if (it) good else AWAY
            val x = cx + inner * .72f
            val y = cy + inner * .72f
            val drawing = sign
            fill.color = page
            canvas.drawCircle(x, y, (if (drawing == null) 7 else 11) * dp, fill)
            if (drawing == null) {
                fill.color = color
                canvas.drawCircle(x, y, 5 * dp, fill)
            } else {
                val half = (badge ?: return@let).size * dp / 2
                drawing.setTint(color)
                drawing.setBounds((x - half).roundToInt(), (y - half).roundToInt(), (x + half).roundToInt(), (y + half).roundToInt())
                drawing.draw(canvas)
            }
        }
    }

    private val good = context.getColor(R.color.wk_good)
    private val page = context.getColor(R.color.wk_page)

    private companion object {
        val FACE = Color.parseColor("#4A3808")
        val AWAY = Color.parseColor("#7D7D7D")
    }
}

/** The bar that turns everything on, with a light round it while it is. */
class GlowBar(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {
    var lit = false
        set(value) { if (field != value) { field = value; invalidate() } }

    private val dp = resources.displayMetrics.density
    private val box = RectF()
    private val good = context.getColor(R.color.wk_good)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.wk_card) }
    private val rim = context.getColor(R.color.wk_edge)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    init { setWillNotDraw(false) }

    override fun onDraw(canvas: Canvas) {
        val edge = 11 * dp
        val round = 26 * dp
        box.set(edge, edge, width - edge, height - edge)
        if (lit) {
            // Wider and fainter, one over the other: a blur that every phone can draw.
            stroke.color = Spectrum.fade(good, .055f)
            for (n in 1..10) {
                stroke.strokeWidth = n * 2 * dp
                canvas.drawRoundRect(box, round, round, stroke)
            }
        }
        canvas.drawRoundRect(box, round, round, fill)
        if (lit) {
            stroke.color = Spectrum.fade(good, .06f)
            for (n in 1..5) {
                stroke.strokeWidth = n * 2 * dp
                canvas.drawRoundRect(box, round, round, stroke)
            }
        }
        stroke.color = if (lit) good else rim
        stroke.strokeWidth = 2 * dp
        canvas.drawRoundRect(box, round, round, stroke)
    }
}

/** This phone, the relays, the other phone, and the voice on its way between them. */
class RouteLine(context: Context, attrs: AttributeSet? = null) : LivingView(context, attrs) {
    var mode = RingMode.OFF
        set(value) { if (field != value) { field = value; invalidate() } }

    override val moving get() = mode == RingMode.TALKING || mode == RingMode.HEARING || mode == RingMode.SEARCHING

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private var across: LinearGradient? = null
    private val shine = context.getColor(R.color.wk_shine)
    private val unlit = context.getColor(R.color.wk_unlit)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        across = LinearGradient(
            0f, 0f, w.toFloat(), 0f,
            intArrayOf(Spectrum.BRONZE, Spectrum.GOLD, shine, Spectrum.GOLD, Spectrum.BRONZE), null, Shader.TileMode.CLAMP,
        )
    }

    override fun paint(canvas: Canvas) {
        val y = height / 2f
        val from = 8 * dp
        val to = width - 8 * dp
        val open = mode == RingMode.READY || mode == RingMode.TALKING || mode == RingMode.HEARING
        line.strokeWidth = 1.5f * dp
        line.shader = if (open) across else null
        line.color = unlit
        canvas.drawLine(from, y, to, y, line)

        dot.shader = if (open) across else null
        dot.color = unlit
        for (i in 0..RELAYS + 1) {
            val end = i == 0 || i == RELAYS + 1
            canvas.drawCircle(from + (to - from) * i / (RELAYS + 1), y, (if (end) 6f else 3.5f) * dp, dot)
        }
        if (mode == RingMode.TALKING || mode == RingMode.HEARING) {
            dot.shader = null
            for (i in 0 until 4) {
                val step = (time * .55f + i / 4f) % 1f
                val along = if (mode == RingMode.TALKING) step else 1f - step
                val x = from + (to - from) * along
                val tint = if (mode == RingMode.TALKING) Spectrum.RED else Spectrum.GREEN
                dot.color = Spectrum.fade(tint, .35f)
                canvas.drawCircle(x, y, 7f * dp, dot)
                dot.color = Color.WHITE
                canvas.drawCircle(x, y, 2.6f * dp, dot)
            }
        }
    }

    private companion object { const val RELAYS = 5 }
}

/** The square to hold a code in, in the colours of the frame around the code itself. */
class ScanFrame(context: Context, attrs: AttributeSet? = null) : LivingView(context, attrs) {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 5 * dp }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        stroke.shader = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(Spectrum.PALE, Spectrum.GOLD, Spectrum.AMBER), null, Shader.TileMode.CLAMP,
        )
    }

    override fun paint(canvas: Canvas) {
        stroke.alpha = (190 + 65 * sin(time * 2.4f)).toInt()
        val edge = stroke.strokeWidth / 2
        canvas.drawRoundRect(edge, edge, width - edge, height - edge, 22 * dp, 22 * dp, stroke)
    }
}
