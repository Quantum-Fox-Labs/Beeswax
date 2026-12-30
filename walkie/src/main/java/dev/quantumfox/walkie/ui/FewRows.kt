package dev.quantumfox.walkie.ui

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.view.children
import androidx.core.widget.NestedScrollView
import dev.quantumfox.walkie.R

/**
 * As high as the first [MOST] notes in it, whatever the size of the writing, and scrolls through the rest.
 * A slide that starts at its left or right edge, up to where the signs of the buttons begin, is not
 * for the list but for the page it is in, so that there is always a way past a long list. A tap there
 * is still the button's.
 */
internal class FewRows(context: Context, attrs: AttributeSet? = null) : NestedScrollView(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val rows = findViewById<ViewGroup>(R.id.wkNotes)
        if (rows.childCount <= MOST) return
        setMeasuredDimension(measuredWidth, minOf(measuredHeight, rows.children.take(MOST).sumOf(View::getMeasuredHeight)))
    }

    private val edge = (EDGE_DP * resources.displayMetrics.density).toInt()
    private var atEdge = false

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            atEdge = event.x < edge || event.x >= width - edge
            // A list still running on stops under the finger, as it does in the middle.
            if (atEdge) smoothScrollBy(0, 0)
        }
        return !atEdge && super.onInterceptTouchEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent) = !atEdge && super.onTouchEvent(event)

    private companion object {
        const val MOST = 5
        /** The room beside the rows, 6, and that inside a button around its sign, 12. */
        const val EDGE_DP = 18
    }
}
