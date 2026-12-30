package dev.quantumfox.walkie.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.children
import androidx.core.view.isVisible
import dev.quantumfox.walkie.R

/** Buttons next to each other, or under each other where they do not fit, as with very large writing. */
internal class SideBySide(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {

    private val gap = (8 * resources.displayMetrics.density).toInt()

    init {
        showDividers = SHOW_DIVIDER_MIDDLE
        dividerDrawable = GradientDrawable().apply { setSize(gap, gap) }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val shown = children.filter { it.isVisible }.toList()
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val wanted = shown.sumOf { it.measure(free, free); it.measuredWidth } + gap * (shown.size - 1)
        val room = MeasureSpec.getSize(widthMeasureSpec) - paddingStart - paddingEnd
        orientation = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED || wanted <= room) HORIZONTAL else VERTICAL
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/**
 * Two children: somebody's name with how they are, and their buttons. The buttons are at the far end, in
 * one line with the picture, and go under the name where that would leave too little of it.
 */
internal class NameAndButtons(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {

    /** For the name. It grows with the writing, and leaves the buttons beside it on a phone 360 dp wide. */
    private val least = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 68f, resources.displayMetrics).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val name = getChildAt(0).layoutParams as LayoutParams
        val buttons = getChildAt(1)
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        buttons.measure(free, free)
        val room = MeasureSpec.getSize(widthMeasureSpec) - name.marginEnd
        val beside = room - buttons.measuredWidth >= least
        orientation = if (beside) HORIZONTAL else VERTICAL
        name.width = if (beside) 0 else ViewGroup.LayoutParams.MATCH_PARENT
        name.weight = if (beside) 1f else 0f
        // Two lines, but not for a word that is wider than one: Android would break it at any letter.
        val written = findViewById<TextView>(R.id.wkName)
        val widest = written.text.split(' ').maxOf { written.paint.measureText(it) }
        val lines = if (widest <= room - (if (beside) buttons.measuredWidth else 0)) 2 else 1
        if (written.maxLines != lines) written.maxLines = lines
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
