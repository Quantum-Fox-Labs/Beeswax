package app.quantumfox.beeswax

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.drawable.ColorDrawable
import android.graphics.text.LineBreaker
import android.os.Build
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentDialog
import androidx.activity.addCallback
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.quantumfox.walkie.ui.WalkieScreen
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import dev.quantumfox.walkie.R as WalkieR

/**
 * The page the app opens with when it was closed altogether: the logo, a line about what it does, and the fox,
 * who sits at the bottom, spins and becomes the Q of "Quantum Fox". Under three seconds, less with a tap. The app
 * starts up behind it meanwhile, so nothing waits for it but the eye. It shows nothing of anybody's.
 */
internal class Opening(private val screen: WalkieScreen, private val onGone: () -> Unit) : ComponentDialog(screen, R.style.Bw_Opening) {

    private val seen = screen.getSharedPreferences("opening", Context.MODE_PRIVATE)
    /** The very first time it stays until it is tapped: that is when people look. */
    private val fox = Fox(screen, waits = !seen.getBoolean(SEEN, false), onOver = ::leave)
    private var leaving = false

    init {
        setContentView(fox)
        fox.setOnClickListener { if (!fox.toEnd()) leave() }
        onBackPressedDispatcher.addCallback { leave() }
        window?.run {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            WindowCompat.setDecorFitsSystemWindows(this, false)
            if (Build.VERSION.SDK_INT >= 28) attributes = attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            WindowCompat.getInsetsController(this, decorView).run { isAppearanceLightStatusBars = false; isAppearanceLightNavigationBars = false }
            decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        setOnDismissListener { bare(); onGone(); screen.veiled = false }
    }

    override fun show() {
        screen.veiled = true
        // What is behind would be seen for a moment before this is there, and is white in the light theme.
        screen.window.decorView.foreground = ColorDrawable(screen.getColor(WalkieR.color.wk_night))
        super.show()
    }

    private fun bare() { screen.window.decorView.foreground = null }

    private fun leave() {
        if (leaving) return
        leaving = true
        seen.edit { putBoolean(SEEN, true) }
        bare()
        fox.animate().alpha(0f).setDuration(LEAVE_MS).withEndAction { if (isShowing) dismiss() }
    }

    companion object {
        private const val LEAVE_MS = 230L
        private const val SEEN = "seen"

        /** By the icon, and not by an invite, a ring or a message: whoever comes in that way has somewhere to be. */
        fun wanted(intent: Intent?) = intent?.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER)
    }
}

/**
 * All of that page. The pictures are cut out of one drawing of the logo, and [Part] says where in it each of them
 * was: drawn there they make up the Q again, so the head stays where it is while the rest of the fox turns into it.
 */
@SuppressLint("ViewConstructor")
private class Fox(context: Context, private val waits: Boolean, private val onOver: () -> Unit) : View(context) {

    private enum class Part(val picture: Int, val x: Float, val y: Float) {
        /** Of the sitting fox, without head and tail. */
        BODY(R.drawable.bw_fox_body, 340f, 360f),
        HEAD(R.drawable.bw_fox_head, 505f, 200f),
        TAIL(R.drawable.bw_fox_tail, 700f, 465f),
        /** The whole letter, on black, so it is laid on as light. */
        Q(R.drawable.bw_fox_q, 395f, 110f),
        /** "uantum Fox" */
        NAME(R.drawable.bw_fox_name, 0f, 0f),
    }

    private class Art(val parts: Map<Part, Bitmap>, val logo: Bitmap)

    private var art: Art? = null
    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; xfermode = LIGHT }
    private val ground = Paint().apply { shader = RadialGradient(0f, 0f, 150 * dp, intArrayOf(0xAAA040FF.toInt(), 0x445A20C0, 0), floatArrayOf(0f, .5f, 1f), Shader.TileMode.CLAMP) }
    private val flash = Paint().apply {
        xfermode = LIGHT
        shader = RadialGradient(960f, 235f, 190f, intArrayOf(-1, 0xFFFFD0FF.toInt(), 0x88A040FF.toInt(), 0x004000FF), floatArrayOf(0f, .12f, .4f, 1f), Shader.TileMode.CLAMP)
    }
    private val words = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(WalkieR.color.wk_white) }
    private val goOn = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(WalkieR.color.wk_accent); textAlign = Paint.Align.CENTER }
    private val by = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(WalkieR.color.wk_night_quiet) }
    private var said: StaticLayout? = null
    private val box = RectF()

    /** Where animations are turned off it stands still, as it is at the end. */
    private val moves = ValueAnimator.areAnimatorsEnabled()
    private var time = if (moves) 0f else GLIDED + 60
    /** And there has to be time to read it. */
    private val end = if (moves) END else END + 900

    /** Where it waits, a tap on the way goes to the end of it, or a second one on the icon would be all they saw. */
    fun toEnd(): Boolean {
        if (!waits || time >= GLIDED + 60) return false
        time = GLIDED + 60
        invalidate()
        return true
    }
    private var last = 0L
    private var over = false

    init {
        // With a keyboard Android would lay a pale tint over all of it, to show where one is.
        defaultFocusHighlightEnabled = false
        contentDescription = context.getString(R.string.bw_opening_spoken, context.getString(R.string.bw_name), context.getString(R.string.bw_opening_line))
            .let { if (waits) it + " " + context.getString(R.string.bw_opening_go_on) else it }
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        // The app is starting at this very moment, and has enough to do on the main thread.
        val load = Executors.newSingleThreadExecutor()
        val main = ContextCompat.getMainExecutor(context)
        load.execute {
            // Without its pictures it is over at once: nobody is to be left in front of an empty page.
            val made = runCatching { load() }.getOrNull()
            main.execute { if (made == null) onOver() else { art = made; invalidate() } }
        }
        load.shutdown()
    }

    private fun sp(size: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size, resources.displayMetrics)

    private fun load() = Art(Part.entries.associateWith { BitmapFactory.decodeResource(resources, it.picture) }, faded(BitmapFactory.decodeResource(resources, WalkieR.drawable.wk_logo)))

    /** Without the edge that it has against the page. */
    private fun faded(logo: Bitmap): Bitmap = Bitmap.createBitmap(logo.width, logo.height, Bitmap.Config.ARGB_8888).also { made ->
        val (w, h) = made.width.toFloat() to made.height.toFloat()
        val canvas = Canvas(made)
        canvas.drawBitmap(logo, 0f, 0f, null)
        val fade = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
        fun gone(toX: Float, toY: Float, from: Float, until: Float) {
            fade.shader = LinearGradient(0f, 0f, toX, toY, intArrayOf(0, BLACK, BLACK, 0), floatArrayOf(0f, from, until, 1f), Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, w, h, fade)
        }
        gone(w, 0f, .05f, .86f)
        gone(0f, h, .1f, .9f)
    }

    /** On a tablet everything is larger. */
    private var large = 1f

    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) {
        large = (min(w, h) / (420 * dp)).coerceIn(1f, 1.7f)
        words.textSize = sp(17f) * large
        by.textSize = sp(14f) * large
        goOn.textSize = sp(17f) * large
        said = null
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(context.getColor(WalkieR.color.wk_night))
        val art = art ?: return
        if (width == 0 || height == 0) return
        val now = SystemClock.uptimeMillis()
        // A start that hangs for a moment makes it late, rather than have it jump.
        if (last != 0L) time += min(now - last, 34L)
        last = now
        draw(canvas, art, time)
        if (time < end) postInvalidateOnAnimation()
        else if (waits) { if (moves) postInvalidateOnAnimation() }
        else if (!over) { over = true; post(onOver) }
    }

    private fun draw(canvas: Canvas, art: Art, t: Float) {
        val w = width.toFloat()
        val h = height.toFloat()
        val shown = if (moves) smooth(part(t, 0f, 220f)) else 1f

        // ---- the logo and the line ----
        val logoWide = min(min(w - paddingLeft - paddingRight - 24 * dp, 440 * dp * large), h * .2f * art.logo.width / art.logo.height)
        val logoTall = logoWide * art.logo.height / art.logo.width
        val logoTop = max(paddingTop + 8 * dp, h * .11f)
        paint.alpha = of255(shown)
        box.set((w - logoWide) / 2, logoTop, (w + logoWide) / 2, logoTop + logoTall)
        canvas.drawBitmap(art.logo, null, box, paint)
        val text = said ?: context.getString(R.string.bw_opening_line).let { line ->
            StaticLayout.Builder.obtain(line, 0, line.length, words, min(w - paddingLeft - paddingRight - 32 * dp, 560 * dp * large).toInt().coerceAtLeast(1))
                .setAlignment(Layout.Alignment.ALIGN_CENTER).setBreakStrategy(LineBreaker.BREAK_STRATEGY_BALANCED).setLineSpacing(3 * dp, 1f).build()
        }.also { said = it }
        words.alpha = of255(shown)
        canvas.save()
        canvas.translate((w - text.width) / 2, logoTop + logoTall + 12 * dp)
        text.draw(canvas)
        canvas.restore()

        // ---- the three places of the fox: sitting, spinning, and as the letter ----
        val top = logoTop + logoTall + 20 * dp + text.height
        // Where it waits, the line under it needs its room as well.
        val under = h - paddingBottom - max(24 * dp, h * .05f)
        val floor = min(h * .9f, if (waits) under - goOn.textSize else h - paddingBottom - 24 * dp)
        val stage = max(floor - top, 60 * dp)
        val sitScale = min(230 * dp * large, stage * .62f) / (FLOOR - EARS)
        val spinScale = min(min(230 * dp * large, stage * .6f), w * .62f) / (2 * RING)
        val nameWide = 2 * RING + GAP + NAME_WIDE * NAME_SCALE
        val nameScale = min(min(w - paddingLeft - paddingRight - 28 * dp, 400 * dp * large), stage * 3.2f) / nameWide
        val middle = top + stage * .52f
        val nameX = w / 2 - (nameWide / 2 - RING) * nameScale

        val p = part(t, CROUCHED, SPUN)
        val went = smooth(p)
        val slid = smooth(part(t, LANDED, GLIDED))
        val x = mix(mix(w / 2 + (CX - SIT_X) * sitScale, w / 2, went), nameX, slid)
        val y = mix(mix(floor - (FLOOR - CY) * sitScale, middle, smooth(min(1f, p * 1.25f))) - sin(PI * p).toFloat() * 18 * dp, middle, slid)
        val scale = mix(mix(sitScale, spinScale, went), nameScale, slid)
        val angle = 720 * inOut(p)
        /** 0 to 1. */
        val speed = if (p > 0 && p < 1) (inOut(min(1f, p + .01f)) - inOut(max(0f, p - .01f))) / .06f else 0f
        val tall = when {
            t < SAT -> 1 + .008f * sin(t / 190)
            t < CROUCHED -> 1 - .1f * smooth(part(t, SAT, CROUCHED))
            else -> 1 - .1f * (1 - smooth(part(p, 0f, .12f)))
        }
        val rest = part(t, SPUN, LANDED + 220)
        val pulse = 1 + if (rest > 0 && rest < 1) .05f * sin(PI * rest).toFloat() else 0f
        val sits = 1 - smooth(part(p, .12f, .42f))
        val ring = smooth(part(p, .28f, .62f))

        /** In the measures of the drawing, turned about the middle of the ring. */
        fun turned(by: Float, what: () -> Unit) {
            canvas.save()
            canvas.translate(x, y)
            canvas.scale(scale * pulse, scale * pulse)
            canvas.rotate(by)
            canvas.translate(-CX, -CY)
            what()
            canvas.restore()
        }
        fun put(which: Part, strength: Float) {
            if (strength <= 0) return
            paint.alpha = of255(strength)
            paint.xfermode = if (which == Part.Q) LIGHT else null
            canvas.drawBitmap(art.parts.getValue(which), which.x, which.y, paint)
            paint.xfermode = null
        }

        if (sits > 0) {
            canvas.save()
            canvas.translate(w / 2, floor + 3 * dp)
            canvas.scale(1f, .07f)
            ground.alpha = of255(shown * sits * (1 - part(p, 0f, .2f)))
            canvas.drawCircle(0f, 0f, 150 * dp, ground)
            canvas.restore()
        }

        // The light it draws after itself, and what it leaves of itself on the way.
        if (speed > .02f) {
            val long = min(40 + 280 * speed, 176f)
            canvas.save()
            canvas.translate(x, y)
            canvas.scale(scale, scale)
            canvas.rotate(angle - 34 - long)
            for (side in COMETS) {
                line.shader = SweepGradient(0f, 0f, side, floatArrayOf(0f, .35f, .7f, 1f).also { for (n in it.indices) it[n] *= long / 360 })
                for ((radius, wide, strength) in ARCS) {
                    line.strokeWidth = wide
                    line.alpha = of255(strength * min(1f, speed * 1.6f))
                    box.set(-radius, -radius, radius, radius)
                    canvas.drawArc(box, 0f, long, false, line)
                }
                canvas.rotate(180f)
            }
            line.shader = null
            canvas.restore()
        }
        if (speed > .05f) for (n in 4 downTo 1) turned(angle - n * 13 * speed) {
            put(Part.Q, ring * .16f)
            put(Part.BODY, sits * .1f)
            put(Part.HEAD, .12f)
        }

        if (p < 1) turned(angle) {
            canvas.save()
            canvas.scale(1 + (1 - tall) * .5f, tall, 0f, FLOOR)
            put(Part.BODY, shown * sits)
            if (ring < 1) put(Part.HEAD, shown)
            canvas.restore()
            val sitting = 1 - smooth(part(p, .05f, .5f))
            canvas.save()
            canvas.translate(mix(TAIL_X, 560f, sitting), mix(TAIL_Y, 868f, sitting))
            canvas.rotate((-20.6f + 2.9f * sin(t / 230)) * sitting)
            val small = mix(1f, .82f, sitting)
            canvas.scale(small, small)
            canvas.translate(-TAIL_X, -TAIL_Y)
            put(Part.TAIL, shown)
            canvas.restore()
        }
        turned(angle) { put(Part.Q, ring) }

        // A flash as it comes to rest.
        val burst = part(t, SPUN - 60, LANDED + 260)
        if (burst > 0 && burst < 1) turned(0f) {
            val strength = sin(PI * burst.pow(.6f)).toFloat()
            flash.alpha = of255(strength)
            canvas.drawCircle(960f, 235f, 190f, flash)
            line.color = 0xFFD8B0FF.toInt()
            line.alpha = of255(strength * .8f)
            line.strokeWidth = 5 * (1 - burst) + .5f
            canvas.drawCircle(CX, CY, RING * (1 + .45f * burst), line)
        }

        // The rest of the name comes out from behind the letter.
        if (slid > 0) {
            val out = smooth(part(t, LANDED + 70, GLIDED + 60))
            val size = nameScale * NAME_SCALE
            val left = nameX + (RING + GAP) * nameScale
            val name = art.parts.getValue(Part.NAME)
            val high = middle - name.height * size / 2 + 20 * nameScale
            canvas.save()
            canvas.clipRect(left, 0f, left + (name.width * size + 6 * dp) * out, h)
            canvas.translate(left - (1 - out) * 40 * dp, high)
            canvas.scale(size, size)
            paint.alpha = of255(out)
            canvas.drawBitmap(name, 0f, 0f, paint)
            canvas.restore()
            by.alpha = of255(out)
            canvas.drawText(context.getString(R.string.bw_opening_by), left + 4 * dp, high - 4 * dp, by)
        }
        if (waits && t > GLIDED) {
            // It breathes a little, for somebody to see that it is their turn.
            val breath = if (moves && t > END) .775f + .225f * cos((t - END) / 420) else 1f
            goOn.alpha = of255(smooth(part(t, GLIDED, END)).coerceAtLeast(if (moves) 0f else 1f) * breath)
            canvas.drawText(context.getString(R.string.bw_opening_go_on), w / 2, h - paddingBottom - max(24 * dp, h * .05f), goOn)
        }
    }

    private companion object {
        // When each piece of it is over, in ms.
        const val SAT = 550f
        const val CROUCHED = SAT + 130
        const val SPUN = CROUCHED + 780
        const val LANDED = SPUN + 110
        const val GLIDED = LANDED + 330
        /** And then the name stands for a moment. */
        const val END = GLIDED + 600

        // Places in the drawing: the middle of the ring and how far it reaches, the ears and the paws of the fox and
        // its middle, and where the tail begins.
        const val CX = 765f
        const val CY = 440f
        const val RING = 327f
        const val EARS = 213f
        const val FLOOR = 905f
        const val SIT_X = 650f
        const val TAIL_X = 719f
        const val TAIL_Y = 521f
        const val NAME_WIDE = 905f
        /** The letters of the name beside the Q, against what they are in the drawing. */
        const val NAME_SCALE = 2.2f
        const val GAP = 26f

        const val BLACK = 0xFF000000.toInt()
        val LIGHT = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
        /** From where they end to their heads: one red, one blue. */
        val COMETS = arrayOf(
            intArrayOf(0x002050FF, 0x667A20FF, 0xBBFF30A0.toInt(), 0xFFFF8A40.toInt()),
            intArrayOf(0x002050FF, 0x662A50FF, 0xBB8A30FF.toInt(), -1),
        )
        /** Each with its radius, its width and its strength. */
        val ARCS = listOf(Triple(272f, 112f, .3f), Triple(322f, 10f, .95f), Triple(222f, 6f, .7f), Triple(348f, 4f, .4f))

        fun part(t: Float, from: Float, to: Float) = ((t - from) / (to - from)).coerceIn(0f, 1f)
        fun smooth(x: Float) = x * x * (3 - 2 * x)
        fun inOut(x: Float) = if (x < .5f) 4 * x * x * x else 1 - (2 - 2 * x).pow(3) / 2
        fun mix(from: Float, to: Float, x: Float) = from + (to - from) * x
        fun of255(x: Float) = (x.coerceIn(0f, 1f) * 255).toInt()
    }
}
