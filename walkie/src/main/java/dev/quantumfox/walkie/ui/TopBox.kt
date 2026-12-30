package dev.quantumfox.walkie.ui

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import dev.quantumfox.walkie.core.shownIn
import dev.quantumfox.walkie.databinding.WkChannelBinding

/**
 * The top of a talk window, whose [page] lies in [parent], where a film or a photo lies for a while: a film over a photo. What
 * is under them is hidden and keeps its place. For a wide one the box is larger: it goes nearly to both sides, and further down, for
 * which the three buttons below move down a little, into the room above the ring. In a group it goes over the status as well.
 * The button to hold never moves.
 */
internal class TopBox(private val page: WkChannelBinding, private val parent: ViewGroup, private val inGroup: () -> Boolean) {
    private val dp = page.root.resources.displayMetrics.density
    private class Lying(val film: Boolean, var wide: Boolean, val placed: () -> Unit)
    private val lying = HashMap<View, Lying>()

    init {
        // The numbers to compare come and go, the status gets another line, or the window was opened this very moment.
        page.wkTalkPanel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (lying.isNotEmpty()) parent.post { if (lying.isNotEmpty()) settle() } }
    }

    /** [placed]: it has its place, or another. [wide]: as far as is known before its first picture. */
    fun lay(view: View, film: Boolean, wide: Boolean = false, placed: () -> Unit = {}) {
        lying[view] = Lying(film, wide, placed)
        settle()
        parent.addView(view, if (film) -1 else parent.indexOfChild(page.root) + 1)
    }

    /** What lay under it can be seen again, unless something else lies there. The view itself may still have to fade. */
    fun lift(view: View) { if (lying.remove(view) != null) settle() }

    /** Gives the [picture] in a [panel] that lies here its size, and shades what it lies under if it is a wide one. */
    fun size(panel: View, picture: View, shade: View, width: Int, height: Int) {
        val wide = width > height
        // It gets its place first, and then comes here again.
        lying[panel]?.let { if (it.wide != wide) { it.wide = wide; return settle() } }
        val room = panel.layoutParams as FrameLayout.LayoutParams
        // Nothing has a place yet: once more when it has.
        if (parent.width == 0 || width <= 0 || height <= 0) return
        shade.isVisible = wide
        val (w, h) = shownIn(parent.width - room.marginStart - room.marginEnd, room.height, width, height)
        val at = picture.layoutParams
        if (at.width == w && at.height == h) return
        at.width = w
        at.height = h
        picture.layoutParams = at
    }

    /** Whether it can be seen, and does not lie under a film. */
    fun onTop(view: View) = lying[view].let { it != null && (it.film || lying.values.none { other -> other.film }) }

    /** A contact's film covers the status, and in a group what is [wide]. Otherwise that says there who is talking. */
    private fun low(what: Lying, wide: Boolean) = if (inGroup()) !wide else !what.film

    private fun settle() {
        val film = lying.values.any { it.film }
        // All alike, or one would stick out from under the other.
        val wide = lying.values.any { it.wide }
        // The numbers are not to be covered, so with them there is no more height.
        val more = if (wide && !page.wkCodeCard.isVisible) MORE * dp else 0f
        for (view in listOf(page.wkUses, page.wkVideoTurn)) view.animate().translationY(more).setDuration(MOVES_MS)
        for ((view, what) in lying) {
            place(view, low(what, wide), ((if (wide) SIDE_WIDE else SIDE) * dp).toInt(), more.toInt())
            // Under a film a screen reader is not to find it either.
            view.importantForAccessibility = if (what.film || !film) View.IMPORTANT_FOR_ACCESSIBILITY_YES else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            what.placed()
        }
        val over = lying.values.any { !low(it, wide) }
        page.wkStatus.isInvisible = over
        // As whom one is there is always to be seen: it goes where the status was.
        page.wkAsWho.translationY = if (over) (page.wkStatus.top - page.wkAsWho.top).toFloat() else 0f
        page.wkRoute.isInvisible = lying.isNotEmpty()
        // With the numbers above it, the dial is further down than this reaches.
        page.wkQualityCard.isInvisible = lying.isNotEmpty() && !page.wkCodeCard.isVisible
    }

    /** Down to the end of the card with the dial, as it is before anything is scrolled, and [more]. Not over the numbers. */
    private fun place(view: View, low: Boolean, side: Int, more: Int) {
        val code = page.wkCodeCard.isVisible
        val under = if (code) page.wkCode else page.wkQualityCard
        val spot = Rect(0, 0, under.width, if (code) 0 else under.height)
        page.root.offsetDescendantRectToMyCoords(under, spot)
        val gap = (GAP * dp).toInt()
        val asWho = page.wkAsWho.isVisible
        val top = if (low) (if (asWho) page.wkAsWho else page.wkStatus).bottom + gap
            else page.wkStatus.top + if (asWho) page.wkAsWho.height + gap else 0
        val height = (spot.bottom + page.wkTalkPanel.scrollY + more - top).coerceIn(((if (code) LEAST_WITH_CODE else LEAST) * dp).toInt(), (MOST * dp).toInt())
        val at = view.layoutParams as FrameLayout.LayoutParams
        if (at.topMargin == top && at.height == height && at.marginStart == side) return
        at.topMargin = top
        at.height = height
        at.marginStart = side
        at.marginEnd = side
        view.layoutParams = at
    }

    companion object {
        private const val GAP = 4
        private const val SIDE = 20
        private const val SIDE_WIDE = 8
        /** Between the three buttons and the round one there are 42. */
        private const val MORE = 36
        private const val MOVES_MS = 150L
        private const val LEAST = 140
        /** There is always more room than this above the numbers, once the page has been laid out. */
        private const val LEAST_WITH_CODE = 72
        const val MOST = 320
    }
}

/** It takes touches, and a screen reader must not offer to press it. */
internal fun View.onlyForFingers() = ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
        super.onInitializeAccessibilityNodeInfo(host, info)
        info.isClickable = false
        info.removeAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK)
    }
})
