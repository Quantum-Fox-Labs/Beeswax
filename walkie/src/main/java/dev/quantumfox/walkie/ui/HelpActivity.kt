package dev.quantumfox.walkie.ui

import android.os.Bundle
import android.text.SpannableString
import android.text.style.BulletSpan
import androidx.annotation.ArrayRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isVisible
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.databinding.WkHelpBinding
import dev.quantumfox.walkie.databinding.WkHelpLineBinding
import dev.quantumfox.walkie.databinding.WkHelpTopicBinding

/**
 * How everything works, for whoever is confused: a topic opens with a tap. The words are in wk_help.xml, the
 * pictures were taken of the app itself and have invented people on them. All of it is in the app and needs no line.
 */
class HelpActivity : WalkieScreen() {
    private lateinit var views: WkHelpBinding
    private val open = mutableSetOf<Topic>()

    private enum class Topic(@DrawableRes val icon: Int, @StringRes val title: Int, @ArrayRes val lines: Int, @DrawableRes val picture: Int = 0) {
        START(R.drawable.wk_ic_walkie, R.string.wk_help_start, R.array.wk_help_start_lines, R.drawable.wk_help_add),
        SURE(R.drawable.wk_ic_check, R.string.wk_help_sure, R.array.wk_help_sure_lines),
        TALK(R.drawable.wk_ic_mic, R.string.wk_help_talk, R.array.wk_help_talk_lines, R.drawable.wk_help_talk),
        RING(R.drawable.wk_ic_ring, R.string.wk_help_ring, R.array.wk_help_ring_lines, R.drawable.wk_help_mute),
        CAMERA(R.drawable.wk_ic_photo, R.string.wk_help_camera, R.array.wk_help_camera_lines, R.drawable.wk_help_photo),
        WRITE(R.drawable.wk_ic_messages, R.string.wk_help_write, R.array.wk_help_write_lines, R.drawable.wk_help_messages),
        GROUPS(R.drawable.wk_ic_people, R.string.wk_help_groups, R.array.wk_help_groups_lines, R.drawable.wk_help_group),
        INCOGNITO(R.drawable.wk_ic_incognito, R.string.wk_help_incognito, R.array.wk_help_incognito_lines, R.drawable.wk_help_join),
        CONNECT(R.drawable.wk_ic_add, R.string.wk_help_connect, R.array.wk_help_connect_lines),
        BURN(R.drawable.wk_ic_burn, R.string.wk_help_burn, R.array.wk_help_burn_lines, R.drawable.wk_help_burn),
        VAULT(R.drawable.wk_ic_vault, R.string.wk_help_vault, R.array.wk_help_vault_lines, R.drawable.wk_help_vault),
        LOCK(R.drawable.wk_ic_shield, R.string.wk_help_lock, R.array.wk_help_lock_lines),
        CARD(R.drawable.wk_ic_person, R.string.wk_help_card, R.array.wk_help_card_lines),
        STUCK(R.drawable.wk_ic_route, R.string.wk_help_stuck, R.array.wk_help_stuck_lines, R.drawable.wk_help_route),
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        views = WkHelpBinding.inflate(layoutInflater)
        setContentView(views.root)
        views.root.background = Honeycomb(this)
        views.root.padForSystemBars {}
        views.wkBack.setOnClickListener { finish() }
        savedInstanceState?.getStringArray(OPEN)?.forEach { name -> Topic.entries.find { it.name == name }?.let(open::add) }
        for (topic in Topic.entries) add(topic)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArray(OPEN, open.map { it.name }.toTypedArray())
    }

    private fun add(topic: Topic) {
        val row = WkHelpTopicBinding.inflate(layoutInflater, views.wkTopics, true)
        row.wkIcon.setImageResource(topic.icon)
        row.wkTitle.setText(topic.title)
        row.wkBar.setOnClickListener {
            if (!open.remove(topic)) open += topic
            show(topic, row)
        }
        show(topic, row)
    }

    private fun show(topic: Topic, row: WkHelpTopicBinding) {
        val now = topic in open
        // Only what somebody opens is made, and stays.
        if (now && row.wkInside.childCount == 1) fill(topic, row)
        row.wkInside.isVisible = now
        row.wkArrow.rotation = if (now) 180f else 0f
        ViewCompat.replaceAccessibilityAction(row.wkBar, AccessibilityActionCompat.ACTION_CLICK, getString(if (now) R.string.wk_section_close else R.string.wk_section_open), null)
    }

    private fun fill(topic: Topic, row: WkHelpTopicBinding) {
        row.wkPicture.isVisible = topic.picture != 0
        if (topic.picture != 0) row.wkPicture.setImageResource(topic.picture)
        val dp = resources.displayMetrics.density
        for (line in resources.getTextArray(topic.lines)) {
            val words = WkHelpLineBinding.inflate(layoutInflater, row.wkInside, true).root
            words.text = SpannableString(line).apply { setSpan(BulletSpan((12 * dp).toInt(), getColor(R.color.wk_gold)), 0, length, 0) }
        }
    }

    private companion object { const val OPEN = "open" }
}
