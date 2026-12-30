package dev.quantumfox.walkie.ui

import android.content.res.ColorStateList
import android.text.SpannableString
import android.text.TextUtils
import android.text.format.DateUtils
import android.text.format.Formatter
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.core.Askable
import dev.quantumfox.walkie.core.Asked
import dev.quantumfox.walkie.core.Connecting
import dev.quantumfox.walkie.core.ContactState
import dev.quantumfox.walkie.core.Doing
import dev.quantumfox.walkie.core.GroupBook
import dev.quantumfox.walkie.core.GroupPart
import dev.quantumfox.walkie.core.LinkEnd
import dev.quantumfox.walkie.core.LinkStatus
import dev.quantumfox.walkie.core.PersonRecord
import dev.quantumfox.walkie.core.Standing
import dev.quantumfox.walkie.core.doing
import dev.quantumfox.walkie.core.endOf
import dev.quantumfox.walkie.core.ticked
import dev.quantumfox.walkie.databinding.WkGroupBinding
import dev.quantumfox.walkie.databinding.WkMemberBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.text.Collator

/**
 * One group: who is in it, asking them to connect, muting it and leaving it, and for its host the ways in, removing somebody, whether they take turns and
 * may ask each other, and ending it.
 * It lies over the conversation; [WalkieActivity] opens and closes it. [link] is the number of the way in
 * that is on the screen in its place, if one is. So can the list of contacts who can be asked in be, and then [asking] is
 * whom has been ticked there: maybe also somebody who cannot be asked any more, see [ticked].
 */
internal class GroupPage(private val screen: WalkieActivity, val id: String, parent: ViewGroup, link: Int? = null, asking: Set<String>? = null) {

    var link = link
        private set
    var asking = asking
        private set
    private val walkie get() = screen.walkie
    private val asks get() = screen.asks
    private val views = WkGroupBinding.inflate(screen.layoutInflater, parent, true)
    private var shown: ContactState? = null
    private var away = false
    private var closed = false
    private var drawn: String? = null
    /** Until when the link on the screen is good. */
    private var goodUntil: Long? = null
    /** The number of a link that has gone from the screen, until it is known what has come of it. */
    private var over: Int? = null
    private var askable: List<Askable> = emptyList()
    private var inviting = false
    private val asked = HashMap<String, WkMemberBinding>()
    private val toAsk = HashMap<String, WkMemberBinding>()
    private val links = HashMap<String, WkMemberBinding>()
    private val people = HashMap<String, WkMemberBinding>()
    private val gone = HashMap<String, WkMemberBinding>()
    private val working: Job

    private fun getString(id: Int, vararg with: Any) = screen.getString(id, *with)
    private fun getColor(id: Int) = screen.getColor(id)

    init {
        views.root.background = Honeycomb(screen)
        views.wkBack.setOnClickListener { if (!back()) screen.closeGroup() }
        views.wkGroupInfo.setOnClickListener {
            val open = !views.wkGroupHelp.isVisible
            views.wkGroupHelp.isVisible = open
            // It is at the top, and the page may have been scrolled.
            if (open) views.wkGroupPanel.smoothScrollTo(0, 0)
        }
        views.wkInvite.setOnClickListener { this.asking = emptySet(); showAgain(); views.wkAskScroll.scrollTo(0, 0) }
        views.wkAskNot.setOnClickListener { back() }
        views.wkAskDo.setOnClickListener { invite() }
        views.wkMakeLink.setOnClickListener { makeLink() }
        views.wkSend.setOnClickListener { drawn?.let(screen::sendLink) }
        views.wkCopy.setOnClickListener { drawn?.let(screen::copySecretly) }
        views.wkTakeBack.setOnClickListener { this.link?.let { asks.takeBack(id, it) } }
        views.wkMute.setOnClickListener { shown?.let { now -> asks.see { walkie.groups.mute(id, !now.contact.muted) } } }
        views.wkQueue.setOnClickListener { shown?.group?.let { now -> asks.see { walkie.groups.queue(id, !now.record.queue) } } }
        views.wkConnect.setOnClickListener { shown?.group?.let { now -> asks.see { walkie.groups.mayAsk(id, !now.record.mayAsk) } } }
        views.wkLeave.setOnClickListener { asks.part(id) }

        working = screen.lifecycleScope.launch {
            walkie.load(id)
            screen.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(walkie.people, walkie.hostsAway, walkie.groups.making) { all, away, making -> Triple(all.firstOrNull { it.contact.id == id }, id in away, id in making) }
                        // There is news at every ping of anybody's, and hardly ever about this group.
                        .distinctUntilChanged { a, b -> a.first?.group == b.first?.group && a.first?.status == b.first?.status && a.second == b.second && a.third == b.third }
                        .collect { (now, away) ->
                            val group = now?.group
                            // Of one that was wiped the conversation says so.
                            if (group == null || group.standing == Standing.WIPED) return@collect screen.closeGroup(id)
                            this@GroupPage.away = away
                            show(now, group)
                        }
                }
                launch { walkie.pictures.collect { views.wkFace.picture = Faces.of(it[id]) } }
                launch { combine(walkie.askable(id), walkie.engine.pictures.pictures, ::Pair).collect { (all, _) -> showAskable(all) } }
                launch { combine(walkie.asked(id), walkie.engine.pictures.pictures, ::Pair).collect { (all, _) -> showAsked(all) } }
                launch {
                    walkie.notes.notes.map { notes -> notes.filter { it.contactId == id }.map { it.id to it.whole } }.distinctUntilChanged().collectLatest {
                        // Counted once it has been quiet for a moment.
                        delay(300)
                        views.wkRoom.text = getString(R.string.wk_group_room, Formatter.formatShortFileSize(screen, walkie.roomOf(id)))
                    }
                }
            }
        }
    }

    fun close() {
        closed = true
        working.cancel()
        (views.root.parent as? ViewGroup)?.removeView(views.root)
    }

    /** Going back closes a link, or the list of whom to ask in, first. True if that was all. */
    fun back(): Boolean = (link != null || asking != null).also { if (it) open(null) }

    private fun open(number: Int?) {
        link = number
        asking = null
        showAgain()
        if (number != null) views.wkLinkPanel.scrollTo(0, 0)
    }

    private fun showAgain() {
        val now = walkie.people.value.firstOrNull { it.contact.id == id } ?: return
        now.group?.let { show(now, it) }
    }

    private fun show(s: ContactState, part: GroupPart) {
        shown = s
        val group = part.record
        views.wkName.text = screen.nameOf(s)
        views.wkFace.initial = initialOf(screen.nameOf(s))
        views.wkFace.there = s.status == LinkStatus.CONNECTED
        views.wkFace.mode = ringOf(s, null, null)
        asks.offerPicture(views.wkFace, id, may = asks.mayPicture(part))
        views.wkStatus.text = screen.standingOf(part, s.status, away)

        val way = part.waysIn.firstOrNull { it.number == link }
        // Used just now, or not good any more.
        if (link != null && way == null) { over = link; link = null }
        over?.let { number ->
            val end = part.endOf(number, goodUntil, System.currentTimeMillis())
            if (end != LinkEnd.COMING) over = null
            // Who it was stands among the people here, and not in front of a locked screen.
            when (end) { LinkEnd.IN -> R.string.wk_group_has_joined; LinkEnd.RAN_OUT -> R.string.wk_group_link_ran_out; else -> null }?.let { screen.whenOpen { screen.toast(it) } }
        }
        if (!part.hosting || !part.goesOn) asking = null
        views.wkLinkPanel.isVisible = way != null
        views.wkAskPanel.isVisible = way == null && asking != null
        views.wkGroupPanel.isVisible = way == null && asking == null
        // What it opens is in there.
        views.wkGroupInfo.isVisible = views.wkGroupPanel.isVisible
        if (way != null) return drawLink(way)
        drawn = null
        if (asking != null) return showAsking(part)

        val hidden = part.goesOn && group.present.any { it.incognito }
        val help = listOfNotNull(
            getString(if (part.hosting) R.string.wk_group_help_host else R.string.wk_group_help),
            getString(if (part.hosting) R.string.wk_connect_help_host else R.string.wk_connect_help).takeIf { group.mayAsk && part.goesOn && !group.waiting },
            getString(R.string.wk_incognito_help_you, isolated(group.me?.name.orEmpty())).takeIf { group.incognito && part.goesOn },
            getString(R.string.wk_incognito_help).takeIf { hidden && !group.incognito },
        ).joinToString("\n\n")
        // Only if it is another: an older phone reads it out each time, and this is drawn whenever somebody speaks.
        if (views.wkGroupHelp.text.toString() != help) views.wkGroupHelp.text = help
        val notice = noticeOf(part, away)
        views.wkGroupNotice.isVisible = notice != null
        notice?.let { views.wkGroupNotice.setText(it.words) }

        views.wkHostPart.isVisible = part.hosting && part.goesOn
        if (part.hosting && part.goesOn) showWaysIn(part)
        views.wkQueue.isVisible = part.hosting && part.goesOn
        views.wkQueueAbout.setText(if (group.queue) R.string.wk_group_queue_on else R.string.wk_group_queue_off)
        views.wkQueue.saySwitch(views.wkQueueSwitch, group.queue)
        views.wkConnect.isVisible = views.wkQueue.isVisible
        views.wkConnectAbout.setText(if (group.mayAsk) R.string.wk_connect_on else R.string.wk_connect_off)
        views.wkConnect.saySwitch(views.wkConnectSwitch, group.mayAsk)

        // Of one that is over nobody knows who else is still in it.
        views.wkPeopleTitle.isVisible = part.goesOn && !group.waiting
        views.wkPeople.isVisible = views.wkPeopleTitle.isVisible
        views.wkPeopleTitle.text = getString(R.string.wk_group_people, group.present.size)
        showPeople(if (views.wkPeople.isVisible) group.present else emptyList(), part)

        views.wkIncognitoAbout.isVisible = part.hosting && hidden

        views.wkGonePart.isVisible = part.unanswered.isNotEmpty()
        views.wkGoneTitle.setText(if (part.goesOn) R.string.wk_group_removed else R.string.wk_group_others)
        rows(views.wkGone, gone, part.unanswered.associateBy { it.person.number.toString() }) { row, one ->
            row.words(one.person.name.ifEmpty { getString(R.string.wk_group_somebody) }, getString(R.string.wk_group_no_answer), dot = null)
            row.wkRing.initial = initialOf(one.person.name)
            row.wkMemberMore.isVisible = false
        }

        // Nothing comes in any more that could make a sound.
        views.wkMute.isVisible = part.goesOn
        views.wkMute.saySwitch(views.wkMuteSwitch, s.contact.muted)
        views.wkLeave.setText(
            when {
                !part.goesOn || part.turnedDown -> R.string.wk_group_forget
                part.hosting -> R.string.wk_group_end
                group.waiting -> R.string.wk_group_give_up_do
                else -> R.string.wk_group_leave
            },
        )
    }

    // ---- the people ----

    private fun showPeople(all: List<PersonRecord>, part: GroupPart) = rows(views.wkPeople, people, all.associateBy { it.number.toString() }) { row, one ->
        val me = one.number == part.record.myNumber
        // Only the host's phone knows who is there, and the others only whether that is. Without a line of its own it does not know either.
        val there = when { me -> null; part.hosting -> if (part.offline) null else one.number in part.there; one.host -> hostIsThere(part); else -> null }
        val online = there?.let { getString(if (it) R.string.wk_is_online else R.string.wk_offline) }
        val how = if (me) getString(if (one.host) R.string.wk_group_host_you else R.string.wk_note_you)
            else listOfNotNull(getString(R.string.wk_group_host).takeIf { one.host }, online).joinToString(" · ")
        val name = one.name.ifEmpty { getString(R.string.wk_group_somebody) }
        val words = listOfNotNull(how.ifEmpty { null }, if (one.incognito) row.wkStatus.incognito() else null, part.connects[one.number]?.let(::standsOf))
        row.words(name, words.reduceOrNull { all, next -> TextUtils.concat(all, " · ", next) } ?: "", there)
        row.wkRing.initial = initialOf(one.name)
        val doing = part.doing(one.number)
        val aloud = getString(R.string.wk_more_who, isolated(name))
        row.wkMemberMore.isVisible = doing.isNotEmpty()
        row.wkMemberMore.contentDescription = aloud
        row.wkMemberMore.setOnClickListener { more(it, one.number) }
        // A tap on the name is for connecting. Who can only be removed keeps that behind the dots.
        if (doing.any { it != Doing.REMOVE && it != Doing.WIPE }) {
            row.tapped { more(row.wkMemberMore, one.number) }
            ViewCompat.replaceAccessibilityAction(row.root, AccessibilityActionCompat.ACTION_CLICK, aloud, null)
        } else row.tapped(null)
    }

    /** How it stands with connecting. That there is something to answer is to be seen. */
    private fun standsOf(now: Connecting): CharSequence? {
        val words = getString(wordsOf(now) ?: return null)
        return if (now.how != Connecting.How.ASKS_YOU) words else SpannableString(words).apply { setSpan(ForegroundColorSpan(getColor(R.color.wk_gold)), 0, length, 0) }
    }

    /** Null while nobody knows, as for a while after every start. */
    private fun hostIsThere(part: GroupPart): Boolean? = when (part.standing) { Standing.HERE -> true; Standing.HOST_AWAY -> if (away) false else null; else -> null }

    private fun more(at: View, number: Int) {
        val part = shown?.group ?: return
        PopupMenu(screen, at).run {
            for (what in part.doing(number)) menu.add(0, what.ordinal, what.ordinal, wordsOf(what))
            setOnMenuItemClickListener {
                when (Doing.entries[it.itemId]) {
                    Doing.ASK -> asks.askToConnect(id, number)
                    Doing.ALLOW -> part.connects[number]?.let { now -> asks.allow(now.ask, said = false) }
                    Doing.DECLINE -> part.connects[number]?.let { now -> asks.refuse(now.ask) }
                    Doing.REMOVE -> asks.remove(id, number, wipe = false)
                    Doing.WIPE -> asks.remove(id, number, wipe = true)
                }
                true
            }
            show()
        }
    }

    /** Makes [list] show [all], each filled by [fill]. */
    private fun <T> rows(list: ViewGroup, rows: HashMap<String, WkMemberBinding>, all: Map<String, T>, fill: (WkMemberBinding, T) -> Unit) {
        settleRows(list, rows, all.keys.toList(), { it.root }) { WkMemberBinding.inflate(screen.layoutInflater, list, false) }
        for ((key, one) in all) fill(rows.getValue(key), one)
    }

    private fun WkMemberBinding.words(name: String, status: CharSequence, dot: Boolean?) {
        wkName.text = name
        wkStatusLine.isVisible = status.isNotEmpty()
        wkStatus.text = status
        wkDot.isVisible = dot != null
        wkDot.imageTintList = ColorStateList.valueOf(getColor(if (dot == true) R.color.wk_good else R.color.wk_text_quiet))
    }

    /** All of the row can be tapped for [what], or, for null, it is only read out. */
    private fun WkMemberBinding.tapped(what: (() -> Unit)?) {
        wkWords.isFocusable = what == null
        if (what != null) {
            if (!root.isClickable) root.lookPressed()
            root.setOnClickListener { what() }
        } else {
            root.setOnClickListener(null)
            root.isClickable = false
            root.background = null
            ViewCompat.setAccessibilityDelegate(root, null)
        }
    }

    // ---- asking contacts in ----

    private fun showAskable(all: List<Askable>) {
        val order = Collator.getInstance()
        askable = all.sortedWith { a, b -> order.compare(a.name, b.name) }
        if (asking != null) showAgain()
    }

    private fun showAsking(part: GroupPart) {
        val ticked = askable.ticked(asking.orEmpty())
        val room = if (part.places > 0) getString(R.string.wk_group_invite_explain, part.places) else getString(R.string.wk_group_invite_explain_full, GroupBook.MOST_PEOPLE)
        views.wkAskAbout.text = if (part.record.present.any { it.incognito }) "$room\n\n${getString(R.string.wk_incognito_asking)}" else room
        views.wkAskNone.isVisible = askable.isEmpty()
        views.wkAskList.isVisible = askable.isNotEmpty()
        views.wkAskDo.text = if (ticked.isEmpty()) getString(R.string.wk_group_invite_do) else getString(R.string.wk_group_invite_do_these, ticked.size)
        views.wkAskDo.isEnabled = ticked.isNotEmpty() && !inviting
        views.wkAskDo.alpha = if (views.wkAskDo.isEnabled) 1f else .5f
        rows(views.wkAskList, toAsk, askable.associateBy { it.contactId }) { row, one ->
            val can = one.why == null
            row.words(one.name, when (one.why) { null -> ""; Askable.Why.IN -> getString(R.string.wk_group_invite_in); Askable.Why.ASKED -> getString(R.string.wk_group_asked) }, dot = null)
            row.face(one.contactId, one.name)
            row.wkMemberMore.isVisible = false
            // Its place stays, so that the names end where the others do.
            row.wkTick.visibility = if (can) View.VISIBLE else View.INVISIBLE
            for (faint in listOf(row.wkRing, row.wkWords)) faint.alpha = if (can) 1f else .6f
            row.tapped(if (can) ({ tick(one.contactId) }) else null)
            if (can) row.root.saySwitch(row.wkTick, one.contactId in ticked)
        }
    }

    private fun WkMemberBinding.face(contactId: String, name: String) {
        wkRing.initial = initialOf(name)
        wkRing.picture = Faces.of(walkie.engine.pictures.of(contactId))
    }

    private fun tick(contactId: String) {
        val now = asking ?: return
        asking = if (contactId in now) now - contactId else now + contactId
        showAgain()
    }

    /** It needs no network: whoever is not there hears of it later, and until then the list on this page says so. But nobody ever would while Beeswax is off. */
    private fun invite() {
        val whom = askable.ticked(asking.orEmpty())
        if (whom.isEmpty() || inviting) return
        if (!walkie.on.value) screen.turnOn()
        inviting = true
        showAgain()
        screen.work {
            val why = try { walkie.groups.invite(id, whom) } finally { inviting = false }
            why?.let { asks.say(it) }
            if (closed) return@work
            if (why == null && asking != null) open(null) else showAgain()
        }
    }

    private fun showAsked(all: List<Asked>) {
        views.wkAskedTitle.isVisible = all.isNotEmpty()
        views.wkAsked.isVisible = all.isNotEmpty()
        rows(views.wkAsked, asked, all.associateBy { it.token }) { row, one ->
            row.words(one.name, getString(wordsOf(one.how)), dot = null)
            row.face(one.contactId, one.name)
            row.wkMemberMore.setImageResource(R.drawable.wk_ic_close)
            row.wkMemberMore.contentDescription = getString(if (one.how == Asked.How.DECLINED) R.string.wk_group_asked_dismiss else R.string.wk_group_asked_back, isolated(one.name))
            row.wkMemberMore.setOnClickListener { asks.takeBack(one) }
        }
    }

    // ---- the ways in ----

    private fun showWaysIn(part: GroupPart) {
        val room = part.places > 0
        val making = id in walkie.groups.making.value
        val make = getString(if (making) R.string.wk_group_link_making else R.string.wk_group_link_make)
        if (views.wkMakeLink.text.toString() != make) views.wkMakeLink.text = make
        views.wkMakeLink.isEnabled = room && !making
        views.wkMakeLink.alpha = if (room && !making) 1f else .5f
        views.wkInviteAbout.text =
            if (room) getString(R.string.wk_group_invite_room, part.places)
            else getString(R.string.wk_group_full, GroupBook.MOST_PEOPLE)
        views.wkLinksTitle.isVisible = part.waysIn.isNotEmpty()
        views.wkLinks.isVisible = part.waysIn.isNotEmpty()
        rows(views.wkLinks, links, part.waysIn.associateBy { it.number.toString() }) { row, way ->
            row.wkRing.isVisible = false
            row.wkIcon.isVisible = true
            row.words(getString(R.string.wk_group_link), getString(R.string.wk_group_link_until, until(way)), dot = null)
            row.root.lookPressed()
            row.wkWords.isFocusable = false
            row.root.setOnClickListener { open(way.number) }
            ViewCompat.replaceAccessibilityAction(row.root, AccessibilityActionCompat.ACTION_CLICK, getString(R.string.wk_group_link_show), null)
            row.wkMemberMore.setImageResource(R.drawable.wk_ic_close)
            row.wkMemberMore.contentDescription = getString(R.string.wk_group_link_back)
            row.wkMemberMore.setOnClickListener { asks.takeBack(id, way.number) }
        }
    }

    private fun until(way: GroupPart.WayIn) =
        DateUtils.formatDateTime(screen, way.expiresAt, DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)

    /** The first of a group waits for Tor, for some minutes at most. It is seen through if this page is closed, and is then on the list. */
    private fun makeLink() {
        if (id in walkie.groups.making.value) return
        if (!walkie.on.value) screen.turnOn()
        screen.work {
            val door = walkie.groups.oneTime(id)
            door.problem?.let { asks.say(it) }
            if (closed) return@work
            // Not over another that has been opened since.
            if (link == null && asking == null) open(door.way?.number)
        }
    }

    private fun drawLink(way: GroupPart.WayIn) {
        if (way.link == drawn) return
        drawn = way.link
        goodUntil = way.expiresAt
        views.wkQr.setImageBitmap(BarcodeEncoder().encodeBitmap(way.link, BarcodeFormat.QR_CODE, 720, 720))
        views.wkLinkExplain.text = getString(R.string.wk_group_link_explain, until(way))
    }
}
