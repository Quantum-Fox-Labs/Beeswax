package dev.quantumfox.walkie.ui

import android.content.Context
import android.content.res.ColorStateList
import android.text.TextPaint
import android.util.TypedValue
import android.widget.TextView
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.databinding.WkTabBinding
import dev.quantumfox.walkie.databinding.WkTabsBinding

/** Along the bottom, in this order. The first three are pages of [WalkieActivity]; the vault is a screen of its own, behind its own door. */
internal enum class Tab(val icon: Int, val title: Int) {
    BEESWAX(R.drawable.wk_ic_walkie, R.string.wk_tab_beeswax),
    CONTACTS(R.drawable.wk_ic_people, R.string.wk_contacts),
    MESSAGES(R.drawable.wk_ic_messages, R.string.wk_messages),
    VAULT(R.drawable.wk_ic_vault, R.string.wk_vault),
}

/** Too little height for everything, as on a phone that lies on its side. */
internal val Context.isLow get() = resources.configuration.screenHeightDp < 480

/** Each of [names] on one line with [room] for it, and all of the same size: [size], or as much smaller as the longest needs. */
internal fun fitAlike(names: List<TextView>, size: Float, room: Float) {
    if (room <= 0) return
    val widest = names.maxOf { name -> TextPaint(name.paint).apply { textSize = size }.measureText(name.text.toString()) }
    for (name in names) name.setTextSize(TypedValue.COMPLEX_UNIT_PX, if (widest <= room) size else size * room / widest * .98f)
}

/** The bar on one of the two screens that have it, so that it looks the same on both. */
internal class Tabs(private val views: WkTabsBinding, tapped: (Tab) -> Unit) {
    private val buttons = mapOf(
        Tab.BEESWAX to views.wkTabHome, Tab.CONTACTS to views.wkTabContacts, Tab.MESSAGES to views.wkTabMessages, Tab.VAULT to views.wkTabVault,
    )

    private val nameSize = views.wkTabHome.wkTabName.textSize

    init {
        for ((which, button) in buttons) {
            button.wkTabIcon.setImageResource(which.icon)
            button.wkTabName.setText(which.title)
            button.root.contentDescription = button.wkTabName.text
            button.root.setOnClickListener { tapped(which) }
        }
        views.root.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ -> if (right - left != oldRight - oldLeft) views.root.post(::fitNames) }
        fit()
    }

    /** On a phone that lies on its side there is no height for the names. */
    fun fit() {
        val low = views.root.context.isLow
        for (button in buttons.values) {
            button.wkTabName.isVisible = !low
            button.root.minimumHeight = ((if (low) 48 else 56) * views.root.resources.displayMetrics.density).toInt()
        }
    }

    /** With very large writing all four get smaller alike, so that none is cut off. */
    private fun fitNames() {
        val names = buttons.values.map { it.wkTabName }
        fitAlike(names, nameSize, views.root.width / names.size - 6 * views.root.resources.displayMetrics.density)
    }

    fun show(here: Tab) = buttons.forEach { (which, button) -> show(button, which == here) }

    private fun show(button: WkTabBinding, here: Boolean) {
        val color = views.root.context.getColor(if (here) R.color.wk_gold else R.color.wk_text_quiet)
        button.root.isSelected = here
        button.wkTabLine.isInvisible = !here
        button.wkTabIcon.imageTintList = ColorStateList.valueOf(color)
        button.wkTabName.setTextColor(color)
    }

    fun showUnheard(count: Int) {
        val resources = views.root.resources
        views.wkTabMessages.wkTabMark.showMark(count)
        views.wkTabMessages.root.contentDescription = listOfNotNull(
            resources.getString(R.string.wk_messages),
            count.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.wk_mark, it, it) },
        ).joinToString(", ")
    }
}
