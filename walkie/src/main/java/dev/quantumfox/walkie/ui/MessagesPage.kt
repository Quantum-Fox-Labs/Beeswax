package dev.quantumfox.walkie.ui

import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.Typeface
import android.text.SpannableString
import android.text.StaticLayout
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.viewbinding.ViewBinding
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.audio.NotePlayer
import dev.quantumfox.walkie.core.AskHere
import dev.quantumfox.walkie.core.ContactState
import dev.quantumfox.walkie.core.GroupDesk
import dev.quantumfox.walkie.core.GroupPart
import dev.quantumfox.walkie.core.GroupTalk
import dev.quantumfox.walkie.core.InviteHere
import dev.quantumfox.walkie.core.Kind
import dev.quantumfox.walkie.core.LinkStatus
import dev.quantumfox.walkie.core.MessageRow
import dev.quantumfox.walkie.core.NoRows
import dev.quantumfox.walkie.core.Note
import dev.quantumfox.walkie.core.Picture
import dev.quantumfox.walkie.core.Shown
import dev.quantumfox.walkie.core.Standing
import dev.quantumfox.walkie.core.Talker
import dev.quantumfox.walkie.core.messageRows
import dev.quantumfox.walkie.databinding.WkFilterBinding
import dev.quantumfox.walkie.databinding.WkInviteBinding
import dev.quantumfox.walkie.databinding.WkMessageBinding
import dev.quantumfox.walkie.databinding.WkMessagesBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.Collator

/**
 * The Messages tab: everybody there is something with, every group, whatever contacts have asked this phone's owner
 * into, and who of a group asks to connect, latest first. A tap opens the conversation, a [ChatPage], and two quick ones the talk window. Which rows there are is decided by [messageRows].
 */
internal class MessagesPage(private val screen: WalkieActivity, private val views: WkMessagesBinding, shown: Shown) {

    private val walkie get() = screen.walkie
    /** By [MessageRow.id]: a [WkMessageBinding], or, where there is something to answer, a [WkInviteBinding]. */
    private val rows = HashMap<String, ViewBinding>()
    private var redraw: () -> Unit = {}
    /** The same one each time, for what is still being read: it draws what there is by then. */
    private val again: () -> Unit = { if (views.root.isVisible) redraw() }
    private var people: List<ContactState> = emptyList()
    private val taps = Taps.on(views.root)
    /** Whoever was tapped a moment ago does not open after all. */
    fun forget() = taps.forget()
    val search = Search(views.wkFind, views.wkSearch) { redraw() }

    var shown = shown
        private set
    private var groupsOpen = false
    private val filters = Shown.entries.associateWith { WkFilterBinding.inflate(LayoutInflater.from(screen), views.wkFilters, true) }

    init {
        views.root.background = Honeycomb(screen)
        views.wkBee.round()
        for ((which, button) in filters) {
            val (title, icon) = when (which) {
                Shown.ALL -> R.string.wk_filter_all to null
                Shown.VOICE -> R.string.wk_filter_voice to R.drawable.wk_ic_mic
                Shown.VIDEOS -> R.string.wk_filter_videos to R.drawable.wk_ic_video
                Shown.GROUPS -> R.string.wk_filter_groups to R.drawable.wk_ic_people
            }
            button.wkFilterName.setText(title)
            button.wkFilterIcon.isVisible = icon != null
            icon?.let(button.wkFilterIcon::setImageResource)
            button.root.setOnClickListener { this.shown = which; showFilter(); views.wkFilterBar.toMiddle(it); redraw() }
        }
        showFilter()
        views.wkCompose.setOnClickListener { compose() }
        views.wkGroupsNew.setOnClickListener { screen.asks.make() }
        views.wkMessagesScroll.setOnScrollChangeListener { _, _, _, _, _ -> look() }
    }

    private fun showFilter() {
        for ((which, button) in filters) {
            val on = which == shown
            button.root.isSelected = on
            button.wkFilterName.setTextColor(screen.getColor(if (on) R.color.wk_ink else R.color.wk_text))
            button.wkFilterIcon.imageTintList = ColorStateList.valueOf(screen.getColor(if (on) R.color.wk_ink else R.color.wk_gold))
        }
    }

    /** To anybody there is a channel with, also somebody there is nothing with yet, or into a group. A new one begins here as well. */
    private fun compose() {
        val order = Collator.getInstance()
        val all = people.filter { it.contact.met && it.group?.goesOn != false }.map { it to screen.nameOf(it) }.sortedWith { a, b -> order.compare(a.second, b.second) }
        if (all.isEmpty()) screen.toast(R.string.wk_compose_none)
        val new = SpannableString(screen.getString(R.string.wk_group_new)).apply {
            for (look in listOf(ForegroundColorSpan(screen.getColor(R.color.wk_gold)), StyleSpan(Typeface.BOLD))) setSpan(look, 0, length, 0)
        }
        // Somebody else has chosen the name of a group, and it can be that of a contact.
        val group = SpannableString(" · " + screen.getString(R.string.wk_group)).apply { setSpan(ForegroundColorSpan(screen.getColor(R.color.wk_text_quiet)), 0, length, 0) }
        val names = all.map { (who, name) -> if (who.group?.record?.name.isNullOrEmpty()) name else TextUtils.concat(isolated(name), group) }
        AlertDialog.Builder(screen).setTitle(R.string.wk_compose)
            .setItems((listOf<CharSequence>(new) + names).toTypedArray()) { _, which -> if (which == 0) screen.asks.make() else screen.openChat(all[which - 1].first.contact.id) }
            .setNegativeButton(R.string.wk_cancel, null)
            .create().showCovered(screen)
    }

    fun show(everybody: Triple<List<ContactState>, List<InviteHere>, List<AskHere>>, notes: List<Note>, playing: NotePlayer.Playing?, pictures: Map<String, Picture>, talk: Map<String, GroupTalk>) {
        val (all, invites, asks) = everybody
        people = all
        redraw = { draw(all, invites, asks, notes, playing, pictures, talk) }
        if (views.root.isVisible) redraw()
    }

    /** Why there may be none of them to be seen. */
    fun showGroups(are: GroupDesk.Are) {
        views.wkGroupsShut.isVisible = are == GroupDesk.Are.SHUT || are == GroupDesk.Are.LATER
        views.wkGroupsShut.setText(if (are == GroupDesk.Are.LATER) R.string.wk_group_later else R.string.wk_group_shut)
        groupsOpen = are == GroupDesk.Are.OPEN
        if (views.root.isVisible) redraw()
    }

    /** Whether this can be seen. It is drawn only then: something changes at every ping, and all the time while a note plays. */
    fun inView(now: Boolean) {
        if (views.root.isVisible == now) return
        views.root.isVisible = now
        if (now) redraw()
    }

    private fun draw(all: List<ContactState>, invites: List<InviteHere>, asks: List<AskHere>, notes: List<Note>, playing: NotePlayer.Playing?, pictures: Map<String, Picture>, talk: Map<String, GroupTalk>) {
        val found = messageRows(
            all, invites, notes, shown, groupsOpen, walkie::isReceiving,
            finds = { search.finds(screen.nameOf(it)) }, findsInvite = { search.finds(screen.asks.nameOf(it)) || search.finds(it.from) },
            asks = asks, findsAsk = { search.finds(screen.asks.whoAsks(it)) || search.finds(it.groupName) },
        )
        val none = when (found.none) {
            null -> null
            NoRows.BY_THAT_NAME -> R.string.wk_search_none
            NoRows.AT_ALL -> R.string.wk_messages_none
            NoRows.OF_THIS_KIND -> R.string.wk_messages_none_kind
            NoRows.GROUPS -> R.string.wk_groups_none
            // It is said above why, or will be known in a moment.
            NoRows.UNKNOWN -> null
        }
        views.wkMessagesNone.isVisible = none != null
        none?.let(views.wkMessagesNone::setText)
        views.wkGroupsNew.isVisible = found.none == NoRows.GROUPS
        val asked = found.rows.filter { it.who == null }.associateBy { it.id }
        settleRows(views.wkList, rows, found.rows.map { it.id }, { it.root }) { id ->
            if (id in asked) WkInviteBinding.inflate(screen.layoutInflater, views.wkList, false)
            else WkMessageBinding.inflate(screen.layoutInflater, views.wkList, false).also { row ->
                fun group() = people.firstOrNull { it.contact.id == id }?.group
                // In a group that is over nobody can talk any more.
                val talk = { if (group()?.goesOn == false) screen.openChat(id) else screen.openWindow(id) }
                taps.on(row.wkRow, id, once = { screen.openChat(id) }, twice = talk)
                // Of a group that was wiped only the conversation is left, which says so.
                taps.on(row.wkRing, id, once = { if (group()?.standing == Standing.WIPED) screen.openChat(id) else screen.openCard(id) }, twice = talk)
                // Two taps are one to a screen reader, which has a menu for this.
                ViewCompat.addAccessibilityAction(row.wkRow, screen.getString(R.string.wk_opens_window)) { _, _ -> talk(); true }
            }
        }
        val tight = tight()
        for ((id, one) in asked) {
            val row = rows.getValue(id) as WkInviteBinding
            one.invite?.let { invite -> drawInvite(row, invite, all.firstOrNull { it.contact.id == invite.contactId }, pictures, tight) }
            one.ask?.let { drawAsk(row, it, tight) }
        }
        this.asked = asked
        look()
        for (one in found.rows) {
            val s = one.who ?: continue
            val contact = s.contact
            val name = screen.nameOf(s)
            val row = rows.getValue(contact.id) as WkMessageBinding
            row.wkName.text = name
            row.wkRing.initial = initialOf(name)
            row.wkRing.picture = Faces.of(pictures[contact.id])
            val there = s.status == LinkStatus.CONNECTED
            row.wkRing.badge = if (s.group == null) ContactRing.Badge.PERSON else ContactRing.Badge.GROUP
            row.wkRing.there = there
            // What the drawing and its colour say, for whoever has the row read out.
            val how = listOfNotNull(screen.getString(R.string.wk_group).takeIf { s.group != null }, screen.getString(if (there) R.string.wk_is_online else R.string.wk_offline)).joinToString(", ")
            if (ViewCompat.getStateDescription(row.wkRow)?.toString() != how) ViewCompat.setStateDescription(row.wkRow, how)
            row.wkRing.contentDescription = screen.getString(R.string.wk_card_open, if (s.group == null) name else isolated(name))
            row.wkForward.isVisible = !tight
            row.wkName.maxLines = if (tight) 2 else 1
            // Whoever is speaking in a group goes before what was said last.
            val speaking = talk[contact.id]?.talkers.orEmpty().filter { it.speaking }
            row.wkKind.imageTintList = ColorStateList.valueOf(screen.getColor(if (speaking.isEmpty()) R.color.wk_gold else R.color.wk_good))
            row.wkStatus.setTextColor(screen.getColor(if (speaking.isEmpty()) R.color.wk_text_quiet else R.color.wk_good))
            row.wkStatus.maxLines = if (speaking.isEmpty()) 1 else 2
            // Of a contact it is said only in Contacts.
            row.wkMuted.isVisible = s.group?.goesOn == true && contact.muted
            val from = one.notes
            if (from.isEmpty()) {
                // A group in which nothing has been said yet, or of which nothing is left.
                row.wkKind.setImageResource(if (speaking.isEmpty()) R.drawable.wk_ic_people else R.drawable.wk_ic_mic)
                row.wkStatus.text = if (speaking.isEmpty()) s.group?.let(::instead) else talkingIn(row, speaking, tight)
                for (none in listOf(row.wkTime, row.wkMark, row.wkNoteBar, row.wkPlay)) none.isVisible = false
                continue
            }
            val now = from.firstOrNull { it.id == playing?.noteId }
            // While one plays the row is about that one, and otherwise about the last.
            val note = now ?: from.last()
            // Play is there for what the row is about, and begins with the first of those that were missed.
            val next = now ?: note.takeIf { it.timed && it.playable }?.let { last -> if (last.mine) last else from.firstOrNull { it.waiting && it.timed } ?: last }
            row.wkTime.text = screen.whenWas(note.at)
            // That somebody is speaking says more than when the last of it was said, and needs the room.
            row.wkTime.isVisible = !tight && speaking.isEmpty()
            // How it stands goes before what was said last, or one that is over would look like any other.
            val apart = s.group?.takeIf { it.apart && now == null }
            row.wkKind.setImageResource(if (speaking.isNotEmpty()) R.drawable.wk_ic_mic else if (apart != null) R.drawable.wk_ic_people else iconOf(note.kind))
            val short = apart?.let(::instead) ?: inShort(note, s.group != null)
            row.wkStatus.text = if (speaking.isNotEmpty()) talkingIn(row, speaking, tight) else if (tight) "${screen.whenWas(note.at)} · $short" else short
            row.wkMark.showMark(from.count(screen.walkie::counts))
            val part = playing?.takeIf { now != null }?.part
            row.wkNoteBar.isVisible = part != null
            row.wkNoteBar.progress = ((part ?: 0f) * 1000).toInt()
            row.wkPlay.isVisible = next != null
            row.wkPlay.setImageResource(if (part != null) R.drawable.wk_stop_round else R.drawable.wk_play_round)
            row.wkPlay.contentDescription =
                if (s.group == null) screen.getString(if (part != null) R.string.wk_message_stop else R.string.wk_message_play, contact.name)
                else screen.getString(if (part != null) R.string.wk_group_stop else R.string.wk_group_play, isolated(name))
            row.wkPlay.setOnClickListener { next?.let { screen.playOrStop(it.id, onwards = true) } }
        }
    }

    private fun drawInvite(row: WkInviteBinding, invite: InviteHere, from: ContactState?, pictures: Map<String, Picture>, tight: Boolean) {
        val group = screen.asks.nameOf(invite)
        row.wkRing.initial = initialOf(invite.from)
        row.wkRing.picture = Faces.of(pictures[invite.contactId])
        row.wkRing.badge = ContactRing.Badge.PERSON
        row.wkRing.there = from?.status == LinkStatus.CONNECTED
        // Each name gets a line at most, or a long one would push the other off.
        val line = lineOf(tight)
        row.wkName.text = screen.getString(R.string.wk_group_invites_you, isolated(cut(invite.from, row.wkName.paint, line)), isolated(cut(group, row.wkName.paint, line)))
        drawBeside(row, invite.at, invite.counts, screen.wordsOf(invite, isolated(invite.from)), tight)
        row.wkJoin.isVisible = invite.open
        row.wkJoin.contentDescription = screen.getString(R.string.wk_group_join_who, isolated(group))
        row.wkJoin.setOnClickListener { screen.asks.join(invite) }
        row.wkDecline.setText(if (invite.over) R.string.wk_group_burn_here_short else R.string.wk_group_decline)
        row.wkDecline.contentDescription = screen.getString(if (invite.over) R.string.wk_group_dismiss_who else R.string.wk_group_decline_who, isolated(group))
        row.wkDecline.setOnClickListener { screen.asks.decline(invite.token) }
    }

    /** Somebody of a group who asks to connect. Whether they are a contact already by another way is not said, nor whether they are there: nobody but the host knows. */
    private fun drawAsk(row: WkInviteBinding, one: AskHere, tight: Boolean) {
        val name = screen.asks.whoAsks(one)
        val group = one.groupName.ifEmpty { screen.getString(R.string.wk_group_this) }
        row.wkRing.initial = initialOf(name)
        // With the comma after it.
        val line = lineOf(tight) - row.wkName.paint.measureText(", ")
        val who = if (one.incognito) row.wkName.named(name, true, line.toInt()) else isolated(cut(name, row.wkName.paint, line))
        row.wkName.text = TextUtils.expandTemplate(screen.getString(R.string.wk_connect_row, "^1", "^2"), who, isolated(cut(group, row.wkName.paint, line)))
        // Both names are cut already, and what is asked is at the end.
        row.wkName.maxLines = Int.MAX_VALUE
        drawBeside(row, one.at, one.counts, screen.getString(R.string.wk_connect_allow_about), tight)
        val aloud = if (one.incognito) screen.getString(R.string.wk_incognito_is, isolated(name)) else isolated(name)
        row.wkJoin.setText(R.string.wk_connect_allow)
        row.wkJoin.contentDescription = screen.getString(R.string.wk_connect_allow_who, aloud)
        row.wkJoin.setOnClickListener { screen.asks.allow(one.id, said = true) }
        row.wkDecline.contentDescription = screen.getString(R.string.wk_connect_decline_who, aloud)
        row.wkDecline.setOnClickListener { screen.asks.refuse(one.id) }
    }

    /** When it came, the red mark, and what there may be to say under it. */
    private fun drawBeside(row: WkInviteBinding, at: Long, counts: Boolean, words: String?, tight: Boolean) {
        row.wkForward.isVisible = !tight
        row.wkTime.isVisible = !tight
        row.wkTime.text = screen.whenWas(at)
        row.wkMark.showMark(if (counts) 1 else 0)
        val status = listOfNotNull(screen.whenWas(at).takeIf { tight }, words).joinToString(" · ")
        row.wkStatus.isVisible = status.isNotEmpty()
        // It is read out when it changes, and this is drawn far more often.
        if (row.wkStatus.text.toString() != status) row.wkStatus.text = status
    }

    /** How wide the words of such a row are. */
    private fun lineOf(tight: Boolean): Float {
        val metrics = screen.resources.displayMetrics
        return (metrics.widthPixels - (if (tight) 104 else 132) * metrics.density - if (tight) 0f else timeWidth()).coerceAtLeast(1f)
    }

    // ---- which invites and questions have been seen ----

    /** Those drawn last, by their rows. */
    private var asked: Map<String, MessageRow> = emptyMap()
    private var inSight = false
    private var looking: Job? = null

    /** Whether somebody can be looking at this page. */
    fun inSight(now: Boolean) {
        if (inSight == now) return
        inSight = now
        if (now) look() else { looking?.cancel(); looking = null }
    }

    /** One whose row has been on the screen for a moment does not count any more. In that moment the mark in it says which one it was that did. */
    private fun look() {
        if (!inSight || looking?.isActive == true || asked.values.none { it.counts }) return
        looking = screen.lifecycleScope.launch {
            // Rows that were made just now have no place yet.
            delay(PLACED_MS)
            while (true) {
                val before = inFront()
                if (before.isEmpty()) break
                delay(SEEN_MS)
                val seen = before.filter { it.key in inFront() }.values
                val invites = seen.mapNotNull { it.invite?.token }
                val asks = seen.mapNotNull { it.ask?.id }
                if (invites.isNotEmpty() && walkie.groups.invitesSeen(invites) != null || asks.isNotEmpty() && walkie.groups.asksSeen(asks) != null) break
            }
        }
    }

    /** Those that count and can be seen at this moment: at least the words, and not only the edge. */
    private fun inFront(): Map<String, MessageRow> = asked.filter { (id, one) ->
        val words = (rows[id] as? WkInviteBinding)?.wkWords
        one.counts && words != null && words.isShown && words.getLocalVisibleRect(seen) && seen.height() * 2 >= words.height
    }
    private val seen = Rect()

    private fun instead(group: GroupPart): String = if (group.waits) screen.getString(R.string.wk_group_waiting) else if (group.apart) screen.standingOf(group) else screen.getString(R.string.wk_group_row_none)

    /** With large writing on a narrow phone the time beside it would leave nothing of the name. */
    private fun tight(): Boolean {
        val metrics = screen.resources.displayMetrics
        return metrics.widthPixels - 186 * metrics.density - timeWidth() < 100 * metrics.density
    }

    private fun timeWidth(): Float =
        android.text.TextPaint().apply { textSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 13f, screen.resources.displayMetrics) }.measureText("12:45 PM")

    /** On two lines, and a long name is cut short: whoever reads it has to see that it is about speaking. */
    private fun talkingIn(row: WkMessageBinding, who: List<Talker>, tight: Boolean): String {
        val metrics = screen.resources.displayMetrics
        // Beside it are the face, the drawings before it, Play, the red number and the arrow.
        val line = (metrics.widthPixels - ((if (tight) 210 else 238) + if (row.wkMuted.isVisible) 24 else 0) * metrics.density).toInt().coerceAtLeast(1)
        val all = screen.talkingOf(who)
        if (StaticLayout.Builder.obtain(all, 0, all.length, row.wkStatus.paint, line).build().lineCount <= 2) return all
        // Not twice as much: a line ends where a word does.
        return screen.talkingOf(who, row.wkStatus.paint, line * 3 / 2)
    }

    private val Note.timed get() = kind == Kind.VOICE || video

    private fun inShort(note: Note, inGroup: Boolean): String {
        val what = when (note.kind) {
            Kind.TEXT -> screen.texts.of(note, again).replace(LINES, " ")
            Kind.FILE -> note.name
            Kind.PHOTO -> screen.getString(R.string.wk_photo)
            else -> screen.getString(R.string.wk_message_timed, screen.getString(if (note.video) R.string.wk_video else R.string.wk_voice), clockOf(note.durationMs))
        }
        return if (note.mine) screen.getString(R.string.wk_message_mine, what) else if (inGroup) screen.getString(R.string.wk_group_said, isolated(screen.speakerOf(note)), what) else what
    }

    private fun iconOf(kind: Kind) = when (kind) {
        Kind.VOICE -> R.drawable.wk_ic_mic
        Kind.VIDEO -> R.drawable.wk_ic_video
        Kind.PHOTO -> R.drawable.wk_ic_photo
        Kind.TEXT -> R.drawable.wk_ic_messages
        Kind.FILE -> R.drawable.wk_ic_file
    }

    private companion object {
        val LINES = Regex("\\s+")
        const val PLACED_MS = 100L
        const val SEEN_MS = 1500L
    }
}
