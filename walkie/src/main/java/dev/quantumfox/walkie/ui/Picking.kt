package dev.quantumfox.walkie.ui

import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.databinding.WkPickDoBinding
import dev.quantumfox.walkie.databinding.WkPickedBinding

/**
 * Several messages at once. Holding one picks it, after that a tap picks another or lets one go, and
 * the [bar] in the place of the [header] says how many there are and what can be done with them.
 * [begun] comes before the first: what plays cannot be stopped in its row any more.
 */
internal class Picking(private val bar: WkPickedBinding, private val header: View, private val begun: () -> Unit, private val redraw: () -> Unit) {

    private val chosen = LinkedHashSet<String>()
    val on get() = chosen.isNotEmpty()
    /** A copy: what is asked about is what was picked then. */
    val ids: Set<String> get() = chosen.toSet()

    /** Being saved. Until that is done nothing can be picked, let go or burned. */
    private var busy = false
    /** What went meanwhile. The choice stays as it is until then, or it would look as if the saving were done. */
    private val gone = HashSet<String>()
    private class Button(val view: View, val fits: () -> Boolean)
    private val buttons = ArrayList<Button>()

    init { bar.wkPickedEnd.setOnClickListener { end() } }

    /** A button for the bar, there while it [fits] what is picked. [said] is for a screen reader, where [name] is too short. */
    fun offer(@DrawableRes icon: Int, @StringRes name: Int, @StringRes said: Int = name, fits: () -> Boolean = { true }, what: () -> Unit) {
        val button = WkPickDoBinding.inflate(LayoutInflater.from(bar.root.context), bar.wkPickedDo, true)
        button.wkPickIcon.setImageResource(icon)
        button.wkPickIcon.imageTintList = ColorStateList.valueOf(bar.root.context.getColor(R.color.wk_gold))
        button.wkPickName.setText(name)
        button.root.contentDescription = bar.root.context.getString(said)
        button.root.setOnClickListener { if (on && !busy) what() }
        buttons += Button(button.root, fits)
    }

    operator fun contains(id: String) = id in chosen

    fun pick(id: String) {
        if (busy) return
        if (!on) begun()
        if (!chosen.remove(id)) chosen += id
        show()
    }

    /** What is no longer there, or no longer to be seen, cannot stay picked. */
    fun keepOnly(there: (String) -> Boolean) {
        if (busy) gone += chosen.filterNot(there) else if (chosen.retainAll { there(it) }) show()
    }

    /** What is picked has changed: it may have arrived, and can be saved now. */
    fun refresh() { if (on) showButtons() }

    fun end() { if (on && !busy) { chosen.clear(); show() } }

    /** [what] answers with those it could not do. They stay picked, so that it can be seen which. */
    suspend fun whileBusy(what: suspend (Set<String>) -> Set<String>) {
        busy = true
        gone.clear()
        show()
        var left = ids
        try { left = what(ids) } finally {
            busy = false
            chosen.retainAll(left - gone)
            show()
        }
    }

    private fun show() {
        // As high as what it takes the place of, so that nothing moves from under the finger.
        if (on && header.isVisible) bar.root.minimumHeight = header.height
        header.isVisible = !on
        bar.root.isVisible = on
        if (on) bar.wkPickedCount.text = if (busy) bar.root.context.getString(R.string.wk_picked_saving) else bar.root.resources.getQuantityString(R.plurals.wk_picked, chosen.size, chosen.size)
        bar.wkPickedEnd.isEnabled = !busy
        bar.wkPickedEnd.alpha = if (busy) .4f else 1f
        showButtons()
        redraw()
    }

    private fun showButtons() {
        for (button in buttons) {
            if (on) button.view.isVisible = button.fits()
            button.view.isEnabled = !busy
            button.view.alpha = if (busy) .4f else 1f
        }
    }

    /**
     * A row while messages are being picked, and after it. [around] is what is held; [parts] are the
     * buttons in it, which pick as well meanwhile. Their own work has to be given to them again each
     * time a row is filled, before this. [at]: the circle goes in the place of this one.
     */
    fun mark(row: View, id: String, around: View, parts: List<View>, at: View? = null, atStart: Boolean = false, words: CharSequence? = null) {
        row.foreground = if (on) PickMark(row, around, at, atStart, id in chosen) else null
        around.contentDescription = if (on) words else null
        // Not isSelected: a list sets that to its own liking.
        ViewCompat.setStateDescription(around, if (on) row.context.getString(if (id in chosen) R.string.wk_picked_yes else R.string.wk_picked_no) else null)
        // One stop for each message, and what else is in the row, as the day, can be reached.
        if (row !== around) row.importantForAccessibility = if (on) View.IMPORTANT_FOR_ACCESSIBILITY_NO else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        for (part in parts) part.importantForAccessibility = if (on) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        if (on) {
            (parts + around + row).forEach { it.setOnClickListener { pick(id) } }
            if (row !== around) row.isFocusable = false
        }
        else if (row !== around) { row.setOnClickListener(null); row.isClickable = false }
    }
}

/** Over a whole row: gold if it is picked, and a circle that says that it can be. */
private class PickMark(private val row: View, private val around: View, private val at: View?, private val atStart: Boolean, private val picked: Boolean) : Drawable() {
    private val dp = row.resources.displayMetrics.density
    private val gold = row.context.getColor(R.color.wk_accent)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** Where [view] is within the row, once that has been laid out. */
    private fun placeOf(view: View) = Rect(0, 0, view.width, view.height).also { if (view !== row) (row as ViewGroup).offsetDescendantRectToMyCoords(view, it) }

    override fun draw(canvas: Canvas) {
        val held = placeOf(around)
        val radius = 11 * dp
        if (picked) {
            paint.style = Paint.Style.FILL
            paint.color = gold
            paint.alpha = 46
            val room = 4 * dp
            canvas.drawRect(0f, held.top - room, row.width.toFloat(), held.bottom + room, paint)
        }
        val place = at?.let(::placeOf)
        val left = atStart != (row.layoutDirection == View.LAYOUT_DIRECTION_RTL)
        val x = place?.exactCenterX() ?: if (left) 28 * dp else row.width - 28 * dp
        val y = (place ?: held).exactCenterY()
        paint.style = Paint.Style.FILL
        paint.color = if (picked) gold else row.context.getColor(R.color.wk_page)
        canvas.drawCircle(x, y, radius, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2 * dp
        paint.color = if (picked) gold else row.context.getColor(R.color.wk_text_quiet)
        canvas.drawCircle(x, y, radius, paint)
        if (!picked) return
        paint.color = row.context.getColor(R.color.wk_night)
        paint.strokeWidth = 2.4f * dp
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        canvas.drawPath(Path().apply { moveTo(x - 5 * dp, y + .3f * dp); lineTo(x - 1.5f * dp, y + 3.8f * dp); lineTo(x + 5.2f * dp, y - 3.6f * dp) }, paint)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(filter: ColorFilter?) = Unit
    @Deprecated("Still asked for") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
