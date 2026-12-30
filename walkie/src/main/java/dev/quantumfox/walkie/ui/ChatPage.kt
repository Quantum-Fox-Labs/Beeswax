package dev.quantumfox.walkie.ui

import android.content.res.ColorStateList
import android.os.SystemClock
import android.text.InputFilter
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.audio.NotePlayer
import dev.quantumfox.walkie.core.Begun
import dev.quantumfox.walkie.core.ChatLook
import dev.quantumfox.walkie.core.ChatScroll
import dev.quantumfox.walkie.core.ChatWatch
import dev.quantumfox.walkie.core.Contact
import dev.quantumfox.walkie.core.ContactState
import dev.quantumfox.walkie.core.GroupPart
import dev.quantumfox.walkie.core.Kind
import dev.quantumfox.walkie.core.LinkStatus
import dev.quantumfox.walkie.core.Note
import dev.quantumfox.walkie.core.NoteBook
import dev.quantumfox.walkie.core.Standing
import dev.quantumfox.walkie.core.Talker
import dev.quantumfox.walkie.core.canGo
import dev.quantumfox.walkie.core.conversation
import dev.quantumfox.walkie.core.groupConversation
import dev.quantumfox.walkie.core.keepable
import dev.quantumfox.walkie.core.missedAfter
import dev.quantumfox.walkie.databinding.WkBubbleBinding
import dev.quantumfox.walkie.databinding.WkChatBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar

/**
 * The conversation with one person: what was typed, files, photos and videos from both sides, and
 * the voice notes of theirs that were missed. Or that in a group, where nothing is live: then all that
 * was said is in it, and whoever is speaking has a bubble at its end, which glows. What there is to be seen at
 * which moment says [ChatWatch]. It lies over the Messages tab; [WalkieActivity] opens
 * and closes it. The big button at the top leads to the talk window, which has everything said.
 */
internal class ChatPage(private val screen: WalkieActivity, val id: String, parent: ViewGroup) {

    private val walkie get() = screen.walkie
    private val views = WkChatBinding.inflate(screen.layoutInflater, parent, true)
    private val bubbles = Bubbles()
    private val watch = ChatWatch()
    private val scroll = ChatScroll()
    private val begun = Begun()
    private val picks = Picking(views.wkPicked, views.wkTop, { walkie.stopKept() }) { bubbles.notifyDataSetChanged() }
    private var contact: Contact? = null
    /** Null with a person. */
    private var group: GroupPart? = null
    /** Of a group, that nothing more can be said there. */
    private var over = false
    /** What is said of it over the field to type in, and what can be done about that. */
    private var notice: GroupNotice? = null
    private var shows = false
    private var inView = false
    private var closed = false
    private var typing = false
    private val working: Job

    private fun getColor(id: Int) = screen.getColor(id)
    private val dp = screen.resources.displayMetrics.density

    init {
        views.root.background = Honeycomb(screen)
        views.wkBack.setOnClickListener { screen.closeChat() }
        views.wkWalkie.setOnClickListener { screen.openWindow(id) }
        views.wkMore.setOnClickListener { showMenu() }
        views.wkPlus.setOnClickListener { add(it) }
        picks.offer(R.drawable.wk_ic_copy, R.string.wk_copy, fits = { picked().all { it.text } }) { copy(picked()) }
        picks.offer(R.drawable.wk_ic_vault, R.string.wk_pick_vault, R.string.wk_vault_save, { picked().any { it.keepable } }) { screen.keep(picks) }
        screen.asks.offerToBurn(picks, ::inGroup, ::picked) { burn(picks.ids) }
        views.wkNoticeDo.setOnClickListener { if (notice?.step == GroupStep.ADD) screen.openGroup(id) else screen.asks.part(id) }
        views.wkBubbles.adapter = bubbles
        views.wkBubbles.itemsCanFocus = true
        // Nothing of one that was burned stays behind in a row that is kept to be used again.
        views.wkBubbles.setRecyclerListener { (it.tag as? WkBubbleBinding)?.run { wkImage.setImageBitmap(null); wkText.text = null; wkBubble.contentDescription = null } }
        views.wkBubbles.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(list: AbsListView, state: Int) { startAt = null; atEnd = endShows() }
            // It also comes in the middle of laying the list out.
            override fun onScroll(list: AbsListView, first: Int, shown: Int, all: Int) { if (list.isLayoutRequested) list.post(::see) else see() }
        })
        // The keyboard takes from below, where the last of it is.
        views.wkBubbles.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop && atEnd) toEnd()
        }
        screen.holdToTalk(views.wkHold, id) { }
        views.wkType.filters = arrayOf(InputFilter.LengthFilter(NoteBook.TEXT_MOST))
        views.wkType.setText(walkie.drafts[id])
        views.wkType.setSelection(views.wkType.length())
        views.wkType.doAfterTextChanged { walkie.drafts[id] = it.toString(); showSend() }
        views.wkType.setOnClickListener { smiles(false) }
        views.wkType.setOnFocusChangeListener { _, on -> if (on) smiles(false) }
        views.wkSendText.setOnClickListener { send() }
        views.wkSmile.setOnClickListener { smiles(!views.wkSmiles.isVisible) }
        views.wkSmiles.adapter = object : ArrayAdapter<String>(screen, 0, SMILES) {
            override fun getView(at: Int, old: View?, parent: ViewGroup) = (old as? TextView ?: TextView(screen).apply {
                gravity = Gravity.CENTER
                textSize = 26f
                minHeight = (48 * dp).toInt()
                setTextColor(getColor(R.color.wk_text))
            }).apply { text = getItem(at) }
        }
        views.wkSmiles.setOnItemClickListener { _, _, at, _ ->
            val field = views.wkType
            val (from, to) = listOf(field.selectionStart, field.selectionEnd).map { it.coerceAtLeast(0) }.sorted()
            field.text.replace(from, to, SMILES[at])
        }
        showSend()
        showTalking(false, connected = false)
        fitWalkie()

        working = screen.lifecycleScope.launch {
            walkie.load(id)
            screen.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { walkie.pictures.collect { views.wkFace.picture = Faces.of(it[id]) } }
                launch {
                    combine(walkie.people, walkie.talking, walkie.playing, walkie.ringIn, walkie.hostsAway) { all, talking, playing, ringing, away ->
                        val now = all.firstOrNull { it.contact.id == id }
                        // Burned, from either side.
                        if (now == null) screen.closeChat(id) else show(now, talking, playing, ringing == id, id in away)
                    }.collect {}
                }
                launch {
                    // With a person only the first of these ever changes.
                    val talk = walkie.groupTalk.map { it[id] }.distinctUntilChanged()
                    val heard = walkie.heardInGroup.map { now -> now?.takeIf { it.groupId == id } }.distinctUntilChanged()
                    combine(walkie.notes.notes, talk, heard) { _, _, _ -> }.collectLatest {
                        while (true) { showNotes(); delay((watch.nextAt ?: break) - SystemClock.elapsedRealtime()) }
                    }
                }
                launch { walkie.notePlaying.collect(bubbles::follow) }
            }
        }
    }

    fun close() {
        closed = true
        working.cancel()
        hideKeyboard()
        (views.root.parent as? ViewGroup)?.removeView(views.root)
    }

    val picking get() = picks.on

    /** Going back lets go of what is picked first, and then closes the smileys. True if that was all. */
    fun back(): Boolean = if (picks.on) true.also { picks.end() } else views.wkSmiles.isVisible.also { if (it) smiles(false) }

    /** Whether it is on the screen, and whether a photo or a video lies over it. Only what can be seen is being read. */
    fun inView(here: Boolean, covered: Boolean) {
        // What is out of sight must not be burned later with something else.
        if (shows && !here) { hideKeyboard(); picks.end() }
        shows = here
        val now = here && !covered
        if (inView == now) return
        inView = now
        if (now) { sayTalking(); views.root.post(::see) }
    }

    /** The keyboard is up. */
    fun typing(now: Boolean) {
        typing = now
        if (now) { views.wkSmiles.isVisible = false; letGo() }
        makeRoom()
    }

    /** For the keyboard and for the smileys, or the field one types in could be pushed off the screen: the button to hold goes, and what is said of a group. */
    private fun makeRoom() {
        val room = !typing && !views.wkSmiles.isVisible
        views.wkHold.isVisible = room && !over
        views.wkNotice.isVisible = notice != null && (room || over)
    }

    /** With a screen reader the button is tapped and not held. The microphone must not stay on once it is gone. */
    private fun letGo() { if (walkie.talking.value == id) walkie.stopTalking() }

    private fun hideKeyboard() = screen.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(views.root.windowToken, 0)

    /** In the place of the keyboard. */
    private fun smiles(open: Boolean) {
        if (open) { hideKeyboard(); views.wkType.requestFocus(); letGo() }
        views.wkSmiles.isVisible = open
        makeRoom()
    }

    // ---- who it is ----

    private fun show(s: ContactState, talking: String?, playing: String?, ringing: Boolean, away: Boolean) {
        contact = s.contact
        s.group?.let { return showGroup(s, it, talking, playing, away) }
        val connected = s.status == LinkStatus.CONNECTED
        if (views.wkName.text.toString() != s.contact.name) views.wkName.text = s.contact.name
        views.wkFace.initial = initialOf(s.contact.name)
        views.wkFace.mode = ringOf(s, talking, playing)
        val color = getColor(if (connected) R.color.wk_good else R.color.wk_text_quiet)
        views.wkDot.imageTintList = ColorStateList.valueOf(color)
        views.wkStatus.setTextColor(color)
        views.wkStatus.setText(
            when {
                ringing -> R.string.wk_rings_you
                playing == id -> R.string.wk_status_hearing
                connected -> R.string.wk_is_online
                s.status == LinkStatus.CONNECTING -> R.string.wk_status_connecting
                else -> R.string.wk_offline
            },
        )
        showTalking(talking == id, connected)
        views.wkHold.contentDescription = screen.getString(R.string.wk_hold_cd, s.contact.name)
    }

    /** The same of a group. What is said there is kept here until the host has it, so it can be said at any time. */
    private fun showGroup(s: ContactState, part: GroupPart, talking: String?, playing: String?, away: Boolean) {
        val before = group
        group = part
        val name = screen.nameOf(s)
        if (views.wkName.text.toString() != name) views.wkName.text = name
        views.wkFace.initial = initialOf(name)
        views.wkFace.mode = ringOf(s, talking, playing)
        val color = getColor(if (s.status == LinkStatus.CONNECTED) R.color.wk_good else R.color.wk_text_quiet)
        views.wkDot.imageTintList = ColorStateList.valueOf(color)
        views.wkStatus.setTextColor(color)
        views.wkStatus.text = screen.standingOrMuted(part, s.status, away)
        if (before == null) beGroup()

        val was = over
        over = !part.goesOn
        if (over && !was) { hideKeyboard(); views.wkSmiles.isVisible = false; letGo() }
        views.wkWriteBar.isVisible = !over
        views.wkWalkie.isVisible = !over
        // Nothing is left of it that either could be about.
        val wiped = part.standing == Standing.WIPED
        views.wkMore.visibility = if (wiped) View.INVISIBLE else View.VISIBLE
        views.wkTitles.isEnabled = !wiped
        showTalking(talking == id, connected = !over)
        views.wkAsWho.showIncognito(part.record)
        views.wkHold.contentDescription = listOfNotNull(screen.getString(R.string.wk_hold_cd, isolated(name)), views.wkAsWho.text.trim().takeIf { views.wkAsWho.isVisible }).joinToString(". ")

        val notice = noticeOf(part, away)
        this.notice = notice
        makeRoom()
        (views.wkNotice.layoutParams as LinearLayout.LayoutParams).run {
            val below = if (over) (10 * dp).toInt() else 0
            if (bottomMargin != below) { bottomMargin = below; views.wkNotice.layoutParams = this }
        }
        // Only if it is another: a screen reader says it each time.
        notice?.let { screen.getString(it.words) }?.let { if (it != views.wkNoticeText.text.toString()) views.wkNoticeText.text = it }
        views.wkNoticeDo.isVisible = notice?.step != null
        when (notice?.step) {
            GroupStep.ADD -> R.string.wk_group_add
            GroupStep.LEAVE -> R.string.wk_group_leave_do
            GroupStep.REMOVE -> R.string.wk_group_burn_here_short
            null -> null
        }?.let(views.wkNoticeDo::setText)

        showNone()
        // Who has what, and what has been missed, is in the group and not in the messages.
        if (before != null && before.record != part.record) { bubbles.notifyDataSetChanged(); picks.refresh() }
    }

    /** Once it is known to be one: its name leads to its page. */
    private fun beGroup() {
        views.wkTitles.lookPressed()
        views.wkTitles.setOnClickListener { screen.openGroup(id) }
        ViewCompat.replaceAccessibilityAction(views.wkTitles, AccessibilityActionCompat.ACTION_CLICK, screen.getString(R.string.wk_group_page), null)
        // What nothing else in it draws beyond its edges is not to be cut off: the light.
        views.wkBubbles.clipChildren = false
        showNotes()
    }

    /** What is said in the place of messages. */
    private fun showNone() {
        val part = group
        views.wkChatNone.isVisible = bubbles.count == 0 && (part == null || part.goesOn || part.record.missed != 0L)
        if (part != null) views.wkChatNone.setText(if (part.record.missed != 0L) R.string.wk_group_missed else R.string.wk_group_chat_none)
    }

    private fun inGroup() = group?.record

    private fun showTalking(talking: Boolean, connected: Boolean) {
        views.wkHold.isActivated = talking
        views.wkHold.alpha = if (connected || talking) 1f else .55f
        views.wkHoldText.setText(if (talking) R.string.wk_chat_talking else R.string.wk_hold_to_talk)
        val ink = getColor(if (talking) R.color.wk_white else R.color.wk_ink)
        views.wkHoldText.setTextColor(ink)
        for (icon in listOf(views.wkWaveLeft, views.wkHoldMic, views.wkWaveRight)) icon.imageTintList = ColorStateList.valueOf(ink)
    }

    /** The name of the person goes before the words on the button, which has its icon as well. */
    private fun fitWalkie() {
        val words = views.wkWalkieName.paint.measureText(screen.getString(R.string.wk_walkie))
        val rest = screen.resources.displayMetrics.widthPixels - words - (4 + 48 + 46 + 14 + 24 + 24 + 5 + 48) * dp
        views.wkWalkieName.isVisible = rest >= 72 * dp
    }

    private fun showMenu() {
        val contact = contact ?: return
        if (group != null) return screen.asks.showMenu(views.wkMore, id, burn = { screen.asks.burn(id, bubbles.notes.map { it.id }) }.takeIf { bubbles.notes.any { inGroup().canGo(listOf(it)) } })
        PopupMenu(screen, views.wkMore).apply {
            menu.add(0, 1, 0, R.string.wk_rename)
            menu.add(0, 2, 1, if (contact.muted) R.string.wk_unmute else R.string.wk_mute)
            if (bubbles.count > 0) menu.add(0, 3, 2, R.string.wk_chat_burn)
            menu.add(0, 4, 3, R.string.wk_remove)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> screen.askText(R.string.wk_rename, R.string.wk_name_hint, contact.name) {
                        screen.lifecycleScope.launch { walkie.engine.rename(id, it) }
                    }
                    2 -> walkie.setMuted(id, !contact.muted)
                    // Those there are now. One that arrives while the question stands was not asked about.
                    3 -> bubbles.notes.map { it.id }.let { ids -> sure(screen.getString(R.string.wk_chat_burn_title), R.string.wk_chat_burn_explain) { ids.forEach(walkie::burnNote) } }
                    4 -> screen.askToRemove(id)
                }
                true
            }
            show()
        }
    }

    private fun sure(title: String, explain: Int, burn: () -> Unit) {
        AlertDialog.Builder(screen).setTitle(title).setMessage(explain)
            .setNegativeButton(R.string.wk_cancel, null)
            .setPositiveButton(R.string.wk_burn_do) { _, _ -> burn() }
            .create().showCovered(screen)
    }

    // ---- writing and sending ----

    private fun showSend() {
        val some = views.wkType.text.isNotBlank()
        views.wkSendText.isEnabled = some
        views.wkSendText.alpha = if (some) 1f else .5f
    }

    private fun send() {
        val text = views.wkType.text.toString().trim()
        if (text.isEmpty()) return
        views.wkType.text.clear()
        scroll.sent()
        screen.work {
            // Not lost if the phone is full.
            walkie.sendText(id, text)?.let { giveBack(text); screen.sayNotSent(it, id) }
        }
    }

    /** In front of what has been typed since. */
    private fun giveBack(text: String) {
        val both = listOf(text, walkie.drafts[id].orEmpty()).filter { it.isNotBlank() }.joinToString("\n")
        if (closed) { walkie.drafts[id] = both; return }
        views.wkType.setText(both)
        views.wkType.setSelection(views.wkType.length())
    }

    private fun add(at: View) = PopupMenu(screen, at).run {
        menu.add(0, 1, 0, R.string.wk_plus_picture)
        menu.add(0, 2, 1, R.string.wk_plus_file)
        setOnMenuItemClickListener { if (it.itemId == 1) screen.pickPicture() else screen.pickFile(); true }
        show()
    }

    // ---- what there is ----

    /** The last of it is on the screen, and stays there when something is added or the keyboard comes. */
    private var atEnd = true

    /** The first unread one, where it was opened. The rows above and under it still grow while they are being read. */
    private var startAt: String? = null

    fun sentSomething() = scroll.sent()

    private fun toEnd() { startAt = null; atEnd = true; views.wkBubbles.post { views.wkBubbles.setSelection(bubbles.count - 1) } }

    private fun toStart() {
        val at = bubbles.look.rows.indexOfFirst { it.note?.id == startAt }
        if (at < 0) return toEnd()
        atEnd = false
        views.wkBubbles.post {
            if (startAt == null) return@post
            views.wkBubbles.doOnNextLayout { if (startAt != null) atEnd = endShows() }
            views.wkBubbles.setSelection(at)
        }
    }

    private fun endShows(): Boolean {
        val list = views.wkBubbles
        val last = list.getChildAt(list.childCount - 1) ?: return true
        return list.lastVisiblePosition >= bubbles.count - 1 && last.bottom <= list.height - list.paddingBottom
    }

    private fun showNotes() {
        // Before the notes: see [ChatWatch.see].
        val talkers = walkie.groupTalk.value[id]?.talkers.orEmpty()
        val mine = walkie.notes.notes.value.filter { it.contactId == id }
        val said = if (walkie.isGroup(id)) mine.groupConversation(walkie::isReceiving) else mine.conversation(walkie::isReceiving)
        val now = watch.see(said, talkers, walkie.heardInGroup.value?.takeIf { it.groupId == id }?.noteId, SystemClock.elapsedRealtime())
        if (inView) sayTalking()
        val before = bubbles.look
        if (now == before) return showNone()
        if (picks.on) now.notes.mapTo(HashSet()) { it.id }.let { there -> picks.keepOnly { it in there } }
        // Several times a second while a file is on its way. Laid out anew each time, nothing in it could be pressed.
        if (now.notes.map(::butHowFar) == before.notes.map(::butHowFar) && now.talkers == before.talkers) { bubbles.goOn(now); picks.refresh(); return }
        bubbles.show(now)
        showNone()
        picks.refresh()
        scroll.after(before, now, atEnd, picking = group != null && picks.on)?.let { if (it.to == null) toEnd() else { startAt = it.to; toStart() } }
        views.root.post(::see)
    }

    /** To somebody who cannot see the bubble. */
    private fun sayTalking() = views.root.sayTalking(begun.of(watch.look.talkers), walkie.talking.value != null)

    private fun butHowFar(note: Note) = if (note.pieces && !note.whole || note.mine) note.copy(there = 0, count = if (note.whole) note.count else 0) else note

    /** What can be read on the screen has been read, once it is on it. What plays has to be played, and a file only stops being new. */
    private fun see() {
        if (!inView) return
        val list = views.wkBubbles
        // Until then the rows are not those of the notes.
        if (!list.isLaidOut || list.isLayoutRequested) return
        for (at in 0 until list.childCount) {
            val note = bubbles.getItem(list.firstVisiblePosition + at)?.takeIf { it.waiting } ?: continue
            // Still empty, or only the top of it: nobody has read that.
            if (note.text && !screen.texts.has(note) || note.photo && !screen.stills.has(note)) continue
            val row = list.getChildAt(at)
            if (row.bottom > list.height && row.top > 0) continue
            when (note.kind) {
                Kind.TEXT, Kind.PHOTO -> walkie.seen(note.id)
                Kind.FILE -> walkie.notes.heard(note.id)
                else -> Unit
            }
        }
    }

    /** Oldest first, as in any conversation. */
    private inner class Bubbles : BaseAdapter() {
        var look = ChatLook()
            private set
        val notes get() = look.notes
        private var playing: NotePlayer.Playing? = null
        private val again = { notifyDataSetChanged(); if (startAt != null) toStart() else if (atEnd) toEnd() }

        fun show(now: ChatLook) { look = now; notifyDataSetChanged() }

        /** Nothing has changed but how far some of them have got, and which can be heard. */
        fun goOn(now: ChatLook) {
            val lit = now.glowing != look.glowing
            look = now
            eachRow { row, note -> if (lit) showLight(row, note); showHowFar(row, note) }
        }

        private fun eachRow(what: (WkBubbleBinding, Note) -> Unit) {
            for (at in 0 until views.wkBubbles.childCount) {
                val row = views.wkBubbles.getChildAt(at).tag as? WkBubbleBinding ?: continue
                getItem(views.wkBubbles.firstVisiblePosition + at)?.let { what(row, it) }
            }
        }

        /** Twenty times a second, so only what moves is touched. */
        fun follow(now: NotePlayer.Playing?) {
            playing = now
            // After a change the rows are not yet those of the notes, and are about to be made anyway.
            if (!views.wkBubbles.isLayoutRequested) eachRow(::showPlaying)
        }

        override fun getCount() = look.size
        /** Null for somebody who speaks. */
        override fun getItem(at: Int) = look.rows.getOrNull(at)?.note
        override fun getItemId(at: Int) = at.toLong()
        override fun areAllItemsEnabled() = false
        // With a keyboard a list only goes to what can be chosen. A finger, or a screen reader, is to press what is in the row.
        override fun isEnabled(position: Int) = !views.wkBubbles.isInTouchMode

        // Those of whoever speaks have rows of their own, so that nothing has to be put back in one.
        override fun getViewTypeCount() = 2
        override fun getItemViewType(at: Int) = if (getItem(at) != null) 0 else 1

        override fun getView(at: Int, old: View?, parent: ViewGroup): View {
            val row = old?.tag as? WkBubbleBinding ?: WkBubbleBinding.inflate(screen.layoutInflater, parent, false).also {
                it.root.tag = it
                it.wkStill.outlineProvider = ViewOutlineProvider.BACKGROUND
                it.wkStill.clipToOutline = true
                it.wkText.maxWidth = ((screen.resources.displayMetrics.widthPixels - 48 * dp) * .82f).toInt()
            }
            // The light reaches beyond the bubble.
            row.root.clipChildren = !walkie.isGroup(id)
            row.root.clipToPadding = row.root.clipChildren
            val (note, talker) = look.rows[at].run { note to talker }
            showDay(row, at)
            if (note == null) return row.root.also { showTalker(row, talker!!, at) }
            showLight(row, note)
            row.wkBubble.updateLayoutParams<LinearLayout.LayoutParams> { gravity = if (note.mine) Gravity.END else Gravity.START }
            val ink = getColor(if (note.mine) R.color.wk_ink else R.color.wk_text)
            val quiet = getColor(if (note.mine) R.color.wk_ink else R.color.wk_text_quiet)

            val inGroup = inGroup()
            row.wkWho.isVisible = inGroup != null && !note.mine
            if (row.wkWho.isVisible) row.showWho(screen.speakerOf(note), inGroup!!.isIncognito(note.author)) else row.wkWho.text = null

            row.wkText.isVisible = note.text
            row.wkText.text = if (note.text) screen.texts.of(note, again) else null
            row.wkText.setTextColor(ink)

            row.wkStill.isVisible = note.photo || note.video
            if (!note.photo && !note.video) row.wkImage.setImageBitmap(null) else {
                val open = note.photo || note.mine || note.heard
                row.wkImage.setImageBitmap(if (open) screen.stills.of(note, again) else null)
                row.wkFilm.isVisible = note.video
                row.wkFilmLength.isVisible = note.video
                row.wkFilmLength.text = clockOf(note.durationMs)
                row.wkStill.contentDescription = screen.getString(if (note.photo) R.string.wk_photo_open else R.string.wk_note_play)
                row.wkStill.setOnClickListener { screen.playOrStop(note.id) }
            }

            row.wkVoice.isVisible = note.kind == Kind.VOICE
            if (note.kind == Kind.VOICE) {
                // One's own is there only in a group, and gold.
                row.wkWave.ink = if (note.mine) ink else null
                row.wkLength.setTextColor(ink)
                // In a group it may be there before the rest of it is. Its picture is made once, and is to be that of all of it.
                row.wkWave.bars = if (note.whole || !walkie.isGroup(id)) screen.waves.of(note, again) else FloatArray(0)
                row.wkLength.text = clockOf(note.durationMs)
                row.wkPlay.setOnClickListener { screen.playOrStop(note.id) }
                showPlaying(row, note)
            }

            row.wkFile.isVisible = note.file
            if (note.file) {
                row.wkFileName.text = note.name
                row.wkFileName.setTextColor(ink)
                row.wkFileSize.setTextColor(quiet)
                row.wkFileIcon.imageTintList = ColorStateList.valueOf(getColor(if (note.mine) R.color.wk_ink else R.color.wk_gold))
                row.wkSave.isVisible = !note.mine && note.whole
                row.wkSave.setOnClickListener { screen.saveFile(note) }
            }

            row.wkUnheard.setText(if (note.video) R.string.wk_unwatched else R.string.wk_unheard)
            showHowFar(row, note)
            row.wkWhen.setTextColor(quiet)
            val got = if (note.mine && inGroup != null) screen.gotOf(inGroup, note) else null
            row.wkTicks.isVisible = note.mine && (inGroup == null || got != null)
            row.wkTicks.setImageResource(if (got?.all ?: note.delivered) R.drawable.wk_ic_arrived else R.drawable.wk_ic_sent)
            // What is written out beside it need not be said twice.
            row.wkTicks.contentDescription = if (got?.short != null) null else got?.words ?: screen.getString(if (note.delivered) R.string.wk_tick_arrived else R.string.wk_tick_sent)
            row.showMissed(at)
            for (part in listOf(row.wkBubble, row.wkStill, row.wkPlay, row.wkSave)) part.setOnLongClickListener { picks.pick(note.id); true }
            if (!picks.on) { row.wkBubble.setOnClickListener(null); row.wkBubble.isClickable = false }
            picks.mark(
                row.root, note.id, row.wkBubble, listOf(row.wkStill, row.wkPlay, row.wkSave), atStart = note.mine,
                words = listOfNotNull(
                    row.wkWho.text.takeIf { row.wkWho.isVisible }, if (note.text) row.wkText.text else screen.getString(kindOf(note)), note.name.takeIf { note.file },
                    clockOf(note.durationMs).takeIf { note.kind == Kind.VOICE || note.video }, row.wkUnheard.text.takeIf { row.wkUnheard.isVisible }, row.wkWhen.text,
                ).joinToString(", "),
            )
            return row.root
        }

        /** With the mark it may be as wide as something typed. */
        private fun WkBubbleBinding.showWho(name: String, incognito: Boolean) {
            val room = (220 * dp).toInt().let { if (incognito) maxOf(it, wkText.maxWidth) else it }
            if (wkWho.maxWidth != room) wkWho.maxWidth = room
            wkWho.text = wkWho.named(name, incognito, room, getColor(R.color.wk_text_quiet))
        }

        /** Over the first of each. */
        private fun showDay(row: WkBubbleBinding, at: Int) {
            // Somebody speaks now.
            val (before, here) = listOf(at - 1, at).map { getItem(it)?.at ?: System.currentTimeMillis() }
            row.wkDay.isVisible = at == 0 || dayOf(before) != dayOf(here)
            row.wkDay.text = nameOfDay(here)
        }

        /** What is new, and what can be heard at this moment. */
        private fun showLight(row: WkBubbleBinding, note: Note) {
            val glows = note.id in look.glowing
            val timed = note.kind == Kind.VOICE || note.video
            val unheard = timed && note.waiting && !glows
            val plain = if (note.mine) R.drawable.wk_bubble_mine else if (unheard) R.drawable.wk_bubble_unheard else R.drawable.wk_bubble_theirs
            if (glows) row.wkBubble.glow(plain, note.mine) else row.wkBubble.setBackgroundResource(plain)
            // It keeps its place when Play takes it away, or the button would move from under the finger.
            row.wkUnheard.visibility = if (unheard) View.VISIBLE else if (timed && !note.mine && note.playable) View.INVISIBLE else View.GONE
        }

        /** Somebody who is speaking. It has the parts of a voice in their places, and as much room, so that nothing moves when that comes. */
        private fun showTalker(row: WkBubbleBinding, one: Talker, at: Int) = row.run {
            wkBubble.glow(R.drawable.wk_bubble_theirs, mine = false)
            wkWho.isVisible = true
            showWho(screen.nameOf(one), one.incognito)
            for (none in listOf(wkText, wkStill, wkFile, wkTicks)) none.isVisible = false
            val green = getColor(R.color.wk_good)
            val room = (12 * dp).toInt()
            wkPlay.setImageResource(R.drawable.wk_ic_mic)
            wkPlay.imageTintList = ColorStateList.valueOf(green)
            wkPlay.setPadding(room, room, room, room)
            // Only a sign here.
            wkPlay.isClickable = false
            wkPlay.isFocusable = false
            wkPlay.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            wkLength.text = clockOf(0)
            wkLength.visibility = View.INVISIBLE
            wkUnheard.visibility = View.INVISIBLE
            wkWhen.setText(if (one.speaking) R.string.wk_chat_talking else R.string.wk_group_coming)
            wkWhen.setTextColor(green)
            wkBubble.contentDescription = if (one.speaking) screen.talkingAloud(listOf(one)) else "${wkWho.text}, ${wkWhen.text}"
            showMissed(at)
        }

        private fun showHowFar(row: WkBubbleBinding, note: Note) {
            val short = inGroup()?.takeIf { note.mine }?.let { screen.gotOf(it, note)?.short }
            // Cut off by the end of a group it gets no further.
            val way = if (short == null) onItsWay(note) else null
            if (note.file) row.wkFileSize.text = listOfNotNull(Formatter.formatShortFileSize(screen, note.size), way).joinToString(" · ")
            row.wkWhen.text = listOfNotNull(
                DateFormat.getTimeFormat(screen).format(note.at),
                way.takeIf { note.video || note.photo },
                short,
            ).joinToString(" · ")
        }

        /** Under the last one before which some did not wait, or over the first if all that is left came after them. */
        private fun WkBubbleBinding.showMissed(at: Int) {
            val after = inGroup()?.missedAfter(notes)
            wkMissed.isVisible = after != null && at == if (after == 0) 0 else look.rows.indexOfFirst { it.note === notes[after - 1] }
            if (!wkMissed.isVisible) return
            val place = if (after == 0) 0 else root.childCount - 1
            if (root.indexOfChild(wkMissed) != place) { root.removeView(wkMissed); root.addView(wkMissed, place) }
        }

        private fun showPlaying(row: WkBubbleBinding, note: Note) {
            if (note.kind != Kind.VOICE) return
            val part = playing?.takeIf { it.noteId == note.id }?.part
            row.wkWave.part = part ?: 0f
            row.wkPlay.setImageResource(if (part != null) R.drawable.wk_stop_round else R.drawable.wk_play_round)
            row.wkPlay.contentDescription = screen.getString(if (part != null) R.string.wk_note_stop else R.string.wk_note_play)
        }
    }

    /** How far it has got, or null once it is there. */
    private fun onItsWay(note: Note): String? {
        val done = if (note.mine) note.there else note.count
        return when {
            note.mine && (note.delivered || done <= 0) || !note.mine && note.whole -> null
            else -> screen.getString(if (note.mine) R.string.wk_note_video_sending else R.string.wk_note_video_coming, done * 100 / note.total.coerceAtLeast(1))
        }
    }

    // ---- several at once; see [Picking] ----

    /** In the order of the conversation. */
    private fun picked() = bubbles.notes.filter { it.id in picks }

    private fun copy(notes: List<Note>) = screen.work {
        val words = withContext(Dispatchers.IO) { notes.mapNotNull { runCatching { String(walkie.fileOf(it.id)) }.getOrNull() } }
        if (words.size < notes.size) return@work screen.toast(R.string.wk_copy_not)
        screen.copySecretly(words.joinToString("\n"))
        picks.end()
    }

    private fun burn(ids: Set<String>) = if (group != null) screen.asks.burn(id, ids) { picks.end() } else sure(
        if (ids.size == 1) screen.getString(R.string.wk_burn_this_title) else screen.resources.getQuantityString(R.plurals.wk_burn_these_title, ids.size, ids.size),
        if (ids.size == 1) R.string.wk_note_burn_explain else R.string.wk_burn_these_explain,
    ) { picks.end(); ids.forEach(walkie::burnNote) }

    private fun kindOf(note: Note) = when (note.kind) { Kind.VOICE -> R.string.wk_voice; Kind.VIDEO -> R.string.wk_video; Kind.PHOTO -> R.string.wk_photo; else -> R.string.wk_file }

    private fun dayOf(at: Long) = Calendar.getInstance().run { timeInMillis = at; get(Calendar.YEAR) * 1000 + get(Calendar.DAY_OF_YEAR) }

    private fun nameOfDay(at: Long): String = when {
        DateUtils.isToday(at) -> screen.getString(R.string.wk_today)
        DateUtils.isToday(at + DateUtils.DAY_IN_MILLIS) -> screen.getString(R.string.wk_yesterday)
        else -> DateUtils.formatDateTime(screen, at, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY)
    }

    private companion object {
        /** All of them from before 2017, so that Android 8 has them too. */
        val SMILES = ("😀 😃 😄 😁 😆 😅 😂 🤣 😊 😇 🙂 🙃 😉 😌 😍 😘 😗 😙 😚 😋 😜 😝 😛 🤑 🤗 🤓 😎 🤡 🤠 😏 😒 😞 😔 😟 😕 🙁 😣 😖 😫 😩 " +
            "😤 😠 😡 😶 😐 😑 😯 😦 😧 😮 😲 😵 😳 😱 😨 😰 😢 😥 🤤 😭 😓 😪 😴 🙄 🤔 🤥 😬 🤐 🤢 🤧 😷 🤒 🤕 😈 👻 💀 👽 🤖 💩 🎃 " +
            "👍 👎 👌 ✌️ 🤞 🤘 🤙 👈 👉 👆 👇 ✋ 👋 👏 🙌 🙏 🤝 💪 ❤️ 💛 💚 💙 💜 🖤 💔 💕 💯 🔥 ✨ ⭐ 🎉 🎁 🎂 ☕ 🍺 🍕 🍯 🐝 🐻 🦊 " +
            "🐶 🐱 🌹 🌻 🌞 🌙 ⚡ ❄️ 🌈 ⚽ 🏀 🎮 🎵 📷 📞 🔒 🔑 🚗 ✈️ 🏠 ✅ ❌ ❓ ❗").split(" ")
    }
}
