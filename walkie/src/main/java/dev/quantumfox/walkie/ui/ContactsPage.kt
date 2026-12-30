package dev.quantumfox.walkie.ui

import android.content.Context
import android.content.res.ColorStateList
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.core.Contact
import dev.quantumfox.walkie.core.ContactState
import dev.quantumfox.walkie.core.GroupDesk
import dev.quantumfox.walkie.core.GroupPart
import dev.quantumfox.walkie.core.LinkStatus
import dev.quantumfox.walkie.core.NoRows
import dev.quantumfox.walkie.core.Picture
import dev.quantumfox.walkie.core.PictureBook
import dev.quantumfox.walkie.core.Role
import dev.quantumfox.walkie.core.Standing
import dev.quantumfox.walkie.core.contactRows
import dev.quantumfox.walkie.core.waitsFor
import dev.quantumfox.walkie.databinding.WkContactsBinding
import dev.quantumfox.walkie.databinding.WkPersonBinding
import kotlinx.coroutines.launch

/**
 * The Contacts tab: this phone's own picture, the ways of adding somebody, and under it two lists, A to Z, of which one is
 * open: everybody, or with [groups] every group. Only a tap goes from one to the other. To slide is to go to the next page.
 */
internal class ContactsPage(private val screen: WalkieActivity, private val views: WkContactsBinding, groups: Boolean) {

    private val walkie get() = screen.walkie
    private val rows = HashMap<String, WkPersonBinding>()
    private var all: List<ContactState> = emptyList()
    private var pictures: Map<String, Picture> = emptyMap()
    private var away: Set<String> = emptySet()
    private var stuck = false
    private var are = GroupDesk.Are.OPENING
    /** Which of the two lists is open. */
    var groups = groups
        private set
    private val nameSize = views.wkListContacts.wkListName.textSize
    val search = Search(views.wkFind, views.wkSearch) { draw() }

    init {
        views.root.background = Honeycomb(screen)
        views.wkAdd.setOnClickListener { addSomebody() }
        views.wkCodes.setOnClickListener {
            screen.menu(it, listOf(R.string.wk_scan_code to screen::scanCode, R.string.wk_my_code to screen::invite))
        }
        for ((tab, title, those) in listOf(Triple(views.wkListContacts, R.string.wk_contacts, false), Triple(views.wkListGroups, R.string.wk_filter_groups, true))) {
            tab.wkListName.setText(title)
            tab.root.setOnClickListener { if (this.groups != those) { this.groups = those; showList(); draw() } }
        }
        views.wkLists.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ -> if (right - left != oldRight - oldLeft) views.wkLists.post(::fitNames) }
        showList()
        views.wkContactsNewGroup.setOnClickListener { screen.asks.make() }
        views.wkContactsInfo.setOnClickListener { views.wkContactsHelp.isVisible = !views.wkContactsHelp.isVisible }
        views.wkMyRing.initial = "+"
        views.wkMe.setOnClickListener {
            if (pictures[PictureBook.ME] == null) return@setOnClickListener screen.choosePicture()
            screen.menu(it, listOf(R.string.wk_me_choose to { screen.choosePicture() }, R.string.wk_me_remove to { screen.setPicture(null) }))
        }
    }

    /** With very large writing both get smaller alike. */
    private fun fitNames() {
        val names = listOf(views.wkListContacts, views.wkListGroups).map { it.wkListName }
        fitAlike(names, nameSize, views.wkListContacts.root.width - 8 * screen.resources.displayMetrics.density)
    }

    private fun showList() {
        for ((tab, here) in listOf(views.wkListContacts to !groups, views.wkListGroups to groups)) {
            tab.root.isSelected = here
            tab.wkListName.setTextColor(screen.getColor(if (here) R.color.wk_gold else R.color.wk_text_quiet))
            tab.wkListLine.isInvisible = !here
        }
        views.wkContactsHelp.setText(if (groups) R.string.wk_groups_about else R.string.wk_contacts_about)
        views.wkContactsInfo.contentDescription = screen.getString(if (groups) R.string.wk_groups_info else R.string.wk_contacts_info)
    }

    fun making(on: Boolean) {
        views.wkMaking.isVisible = on
        views.wkAdd.isEnabled = !on
        views.wkCodes.isEnabled = !on
    }

    /** By a link or by a QR code, from either side. */
    private fun addSomebody() {
        val ways = listOf(
            R.string.wk_add_link to screen::invite, R.string.wk_paste to screen::pasteLink,
            R.string.wk_scan to screen::scanCode, R.string.wk_my_code_show to screen::invite,
        )
        AlertDialog.Builder(screen).setTitle(R.string.wk_add)
            .setItems(ways.map { screen.getString(it.first) }.toTypedArray()) { _, which -> ways[which].second() }
            .create().showCovered(screen)
    }

    /** [away]: see [dev.quantumfox.walkie.Walkie.hostsAway]. */
    fun show(all: List<ContactState>, pictures: Map<String, Picture>, away: Set<String>) {
        this.all = all
        this.pictures = pictures
        this.away = away
        if (views.root.isVisible) draw()
    }

    /** See [dev.quantumfox.walkie.core.WalkieEngine.stuck]. */
    fun showStuck(now: Boolean) { stuck = now; if (views.root.isVisible) draw() }

    /** Why there may be no groups to be seen. */
    fun showGroups(are: GroupDesk.Are) { this.are = are; if (views.root.isVisible) draw() }

    /** Whether this tab can be seen. It is drawn only then: something changes at every ping. */
    fun inView(now: Boolean) {
        if (views.root.isVisible == now) return
        views.root.isVisible = now
        if (now) draw()
    }

    private fun draw() {
        val mine = pictures[PictureBook.ME]
        views.wkMyRing.picture = Faces.of(mine)
        views.wkMeAbout.setText(if (mine == null) R.string.wk_me_none else R.string.wk_me_some)
        val listed = contactRows(all, groups, are == GroupDesk.Are.OPEN, screen::nameOf, search::finds)
        val found = listed.rows
        val none = when {
            groups && are == GroupDesk.Are.SHUT -> R.string.wk_group_shut
            groups && are == GroupDesk.Are.LATER -> R.string.wk_group_later
            !groups && stuck && found.isEmpty() -> R.string.wk_stuck
            else -> when (listed.none) {
                NoRows.BY_THAT_NAME -> if (groups) R.string.wk_groups_search_none else R.string.wk_search_none
                NoRows.GROUPS -> R.string.wk_groups_none_here
                // It is known in a moment.
                NoRows.UNKNOWN, null -> null
                else -> R.string.wk_nobody
            }
        }
        views.wkContactsNone.isVisible = none != null
        none?.let(views.wkContactsNone::setText)
        views.wkContactsNewGroup.isVisible = groups && are == GroupDesk.Are.OPEN
        settleRows(views.wkList, rows, found.map { it.contact.id }, { it.root }) { id -> if (groups) groupRow(id) else
            WkPersonBinding.inflate(screen.layoutInflater, views.wkList, false).also { row ->
                row.root.setOnClickListener { screen.openWindow(id) }
                row.wkRing.setOnClickListener { screen.openCard(id) }
                for (held in listOf(row.root, row.wkRing)) {
                    held.setOnLongClickListener { screen.askToRemove(id); true }
                    ViewCompat.replaceAccessibilityAction(
                        held, AccessibilityActionCompat.ACTION_LONG_CLICK, screen.getString(R.string.wk_remove), null,
                    )
                }
                for (button in listOf(row.wkDo, row.wkTalk)) button.setOnClickListener { screen.openWindow(id) }
                row.wkWrite.setOnClickListener { screen.openChat(id) }
                row.wkPersonMore.setOnClickListener { screen.personMenu(it, id) }
            }
        }
        for (s in found) {
            if (s.group != null) { drawGroup(rows.getValue(s.contact.id), s, s.group); continue }
            val contact = s.contact
            val row = rows.getValue(contact.id)
            val connected = s.status == LinkStatus.CONNECTED
            row.wkName.text = contact.name
            row.wkRing.initial = initialOf(contact.name)
            row.wkRing.picture = Faces.of(pictures[contact.id])
            row.wkRing.contentDescription = screen.getString(R.string.wk_card_open, contact.name)
            row.wkStatus.text = screen.howIs(s)
            row.wkDot.imageTintList = ColorStateList.valueOf(screen.getColor(if (connected) R.color.wk_good else R.color.wk_text_quiet))
            row.wkDo.isVisible = contact.invited
            // Also with somebody who is offline: what was said and written is there, and what is written goes once they are back.
            row.wkTalk.isVisible = !contact.invited && contact.waitsFor == null
            // Nothing written to somebody never met yet would arrive if the invite has run out. The talk window says so.
            row.wkWrite.isVisible = contact.met
            row.wkTalk.setBackgroundResource(if (connected) R.drawable.wk_box_gold else R.drawable.wk_box)
            row.wkTalk.contentDescription = screen.getString(R.string.wk_talk_cd, contact.name)
            row.wkWrite.contentDescription = screen.getString(R.string.wk_write_cd, contact.name)
            row.wkPersonMore.contentDescription = screen.getString(R.string.wk_more_who, contact.name)
        }
    }

    // ---- a group, in the same kind of row ----

    private fun groupRow(id: String) = WkPersonBinding.inflate(screen.layoutInflater, views.wkList, false).also { row ->
        fun group() = all.firstOrNull { it.contact.id == id }?.group
        // In one that is over nobody can talk any more, and of one that was wiped only the conversation is left, which says so.
        row.root.setOnClickListener { if (group()?.goesOn == false) screen.openChat(id) else screen.openWindow(id) }
        row.wkRing.setOnClickListener { if (group()?.standing == Standing.WIPED) screen.openChat(id) else screen.openCard(id) }
        row.wkTalk.setOnClickListener { screen.openWindow(id) }
        row.wkWrite.setOnClickListener { screen.openChat(id) }
        row.wkPersonMore.setOnClickListener { screen.asks.showMenu(it, id) }
        row.wkRing.badge = ContactRing.Badge.GROUP
        row.wkDo.isVisible = false
        // The sign of a group on its picture has that colour already, and here the words are longer.
        row.wkDot.isVisible = false
    }

    private fun drawGroup(row: WkPersonBinding, s: ContactState, part: GroupPart) {
        val name = screen.nameOf(s)
        val aloud = isolated(name)
        val there = s.status == LinkStatus.CONNECTED
        row.wkName.text = name
        row.wkRing.initial = initialOf(name)
        row.wkRing.picture = Faces.of(pictures[s.contact.id])
        row.wkRing.there = there
        row.wkRing.contentDescription = screen.getString(R.string.wk_card_open, aloud)
        row.wkStatus.text = screen.standingOrMuted(part, s.status, s.contact.id in away)
        row.wkTalk.isVisible = part.goesOn
        // Nothing is left that it could lead to.
        row.wkPersonMore.isInvisible = part.standing == Standing.WIPED
        row.wkTalk.setBackgroundResource(if (there) R.drawable.wk_box_gold else R.drawable.wk_box)
        row.wkTalk.contentDescription = screen.getString(R.string.wk_talk_cd, aloud)
        row.wkWrite.contentDescription = screen.getString(R.string.wk_write_cd, aloud)
        row.wkPersonMore.contentDescription = screen.getString(R.string.wk_more_who, aloud)
    }
}

// What the row of a contact and their card have in common.

/** By this phone's owner, and nobody has joined with it yet. Who waits for somebody of a group is not: there is nothing to send, and nothing to do but wait. */
internal val Contact.invited get() = role == Role.HOST && !met && waitsFor == null

/** Under their name. */
internal fun Context.howIs(s: ContactState): String = listOfNotNull(
    when {
        s.status == LinkStatus.CONNECTED -> getString(R.string.wk_ready)
        s.contact.invited -> getString(R.string.wk_status_invite)
        // The only one that waiting will not mend.
        s.status == LinkStatus.REFUSED -> describe(s, null, null)
        else -> waitingOf(s.contact) ?: getString(R.string.wk_offline)
    },
    getString(R.string.wk_muted).takeIf { s.contact.muted },
    rangOf(s.contact.missedRings),
).joinToString(" · ")

internal fun Context.menu(at: View, items: List<Pair<Int, () -> Unit>>) = PopupMenu(this, at).apply {
    items.forEachIndexed { n, (name, _) -> menu.add(0, n, n, name) }
    setOnMenuItemClickListener { items[it.itemId].second(); true }
    show()
}

/** Behind their three dots. */
internal fun WalkieActivity.personMenu(at: View, id: String) {
    val contact = walkie.engine.contacts.value.firstOrNull { it.contact.id == id }?.contact ?: return
    menu(at, listOfNotNull(
        R.string.wk_rename to {
            askText(R.string.wk_rename, R.string.wk_name_hint, contact.name) {
                lifecycleScope.launch { walkie.engine.rename(id, it) }
            }
        },
        (if (contact.muted) R.string.wk_unmute else R.string.wk_mute).to { walkie.setMuted(id, !contact.muted) }.takeIf { contact.met },
        (if (contact.waitsFor != null) R.string.wk_group_burn_here_short else R.string.wk_remove) to { askToRemove(id) },
    ))
}
