package dev.quantumfox.walkie.ui

import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.isVisible
import dev.quantumfox.tor.TorState
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.core.AskHere
import dev.quantumfox.walkie.core.Asked
import dev.quantumfox.walkie.core.Burning
import dev.quantumfox.walkie.core.Connecting
import dev.quantumfox.walkie.core.GroupBook
import dev.quantumfox.walkie.core.GroupDesk
import dev.quantumfox.walkie.core.GroupPart
import dev.quantumfox.walkie.core.GroupProblem
import dev.quantumfox.walkie.core.GroupRecord
import dev.quantumfox.walkie.core.Invite
import dev.quantumfox.walkie.core.InviteHere
import dev.quantumfox.walkie.core.MadeUpNames
import dev.quantumfox.walkie.core.Note
import dev.quantumfox.walkie.core.PersonRecord
import dev.quantumfox.walkie.core.Picture
import dev.quantumfox.walkie.core.asksHere
import dev.quantumfox.walkie.core.burning
import dev.quantumfox.walkie.core.byInvite
import dev.quantumfox.walkie.core.canAnswer
import dev.quantumfox.walkie.core.canGo
import dev.quantumfox.walkie.core.canJoin
import dev.quantumfox.walkie.core.canTakeBack
import dev.quantumfox.walkie.core.cleanName
import dev.quantumfox.walkie.core.connecting
import dev.quantumfox.walkie.databinding.WkGroupAskBinding
import kotlinx.coroutines.flow.first

/** The questions about groups, and what is done and said after each. */
internal class GroupAsks(private val screen: WalkieActivity) {

    private val walkie get() = screen.walkie
    private val desk get() = screen.walkie.groups

    private fun getString(id: Int, vararg with: Any) = screen.getString(id, *with)
    /** As it stands in a sentence. */
    private fun nameIn(group: GroupRecord) = isolated(screen.nameOf(group))

    // ---- a new one, and coming into one ----

    fun make() = whenKnown {
        if (desk.records.value.groups.count { it.hosting && it.state == GroupRecord.State.IN } >= GroupBook.MOST_HOSTED) return@whenKnown say(GroupProblem.TOO_MANY, hosting = true)
        askNames(getString(R.string.wk_group_new), R.string.wk_group_new_about, R.string.wk_group_make, named = true) { name, me, _ ->
            screen.work {
                val made = desk.make(name, me)
                made.problem?.let { return@work say(it, hosting = true) }
                // The next step, if there is anybody for it: whom to ask in. It can be left out.
                screen.openGroup(made.groupId!!, asking = walkie.engine.contacts.value.any { it.contact.met })
                // Others depend on this phone from now on, so this is asked again even if it was once before.
                screen.whenOpen { if (!screen.mayStayOpen) screen.askToStayOpen() }
            }
        }
    }

    /** With a link, wherever it came from. */
    fun join(way: Invite) = whenKnown {
        desk.refuses(way)?.let { return@whenKnown say(it) }
        val same = desk.inBy(way) ?: return@whenKnown askToJoin(way)
        val title = if (same.waiting) getString(R.string.wk_group_twice_waiting_title) else getString(R.string.wk_group_twice_title, nameIn(same))
        ask(title, getString(if (same.waiting) R.string.wk_group_twice_waiting else R.string.wk_group_twice), R.string.wk_group_twice_do, danger = false) { askToJoin(way) }
    }

    private fun askToJoin(way: Invite) = askNames(getString(R.string.wk_group_join), R.string.wk_group_join_about, R.string.wk_group_join_do, named = false, getString(R.string.wk_incognito_about_link)) { _, me, incognito ->
        if (!walkie.on.value) screen.turnOn()
        screen.work {
            val joined = desk.join(way, me, incognito)
            joined.problem?.let { return@work say(it) }
            screen.openChat(joined.groupId!!)
        }
    }

    /** With an invite in Messages. Nothing opens by itself after that: its row says what comes of it, and then there is the group's. */
    fun join(invite: InviteHere) {
        if (!desk.records.value.canJoin(invite.token)) return
        // Taken back while the question stands, there is nothing to say yes to.
        askNames(getString(R.string.wk_group_join_who, isolated(nameOf(invite))), R.string.wk_group_invite_about, R.string.wk_group_join_do, named = false, getString(R.string.wk_incognito_about_invite, isolated(invite.from)), stands = { desk.records.value.canJoin(invite.token) }) { _, me, incognito ->
            if (!walkie.on.value) screen.turnOn()
            see { desk.join(invite.token, me, incognito) }
        }
    }

    /** The other answer to it, or it is put away. */
    fun decline(token: String) = once(token) { desk.decline(token) }

    fun nameOf(invite: InviteHere): String = invite.groupName.ifEmpty { getString(R.string.wk_group_this) }

    /** They open a moment after the app does, and what is asked depends on what is in them. */
    private fun whenKnown(then: () -> Unit) = screen.work {
        when (desk.are.first { it != GroupDesk.Are.OPENING }) {
            GroupDesk.Are.LATER -> say(GroupProblem.LATER)
            GroupDesk.Are.SHUT -> say(GroupProblem.SHUT)
            else -> screen.whenOpen(then)
        }
    }

    /**
     * [named]: the group needs one as well. One's own is asked for only the first time, and can be changed after that. It goes when it no longer [stands].
     * With [hidden], which says what that is worth, one can be incognito instead. That has a name of its own, which is not kept for another time, and one's own
     * is not said then.
     */
    private fun askNames(title: String, about: Int, ok: Int, named: Boolean, hidden: String? = null, stands: (() -> Boolean)? = null, done: (name: String, me: String, incognito: Boolean) -> Unit) {
        val views = WkGroupAskBinding.inflate(screen.layoutInflater)
        val keyboard = screen.getSystemService(InputMethodManager::class.java)
        val known = desk.myName
        views.wkAskServer.isVisible = named
        views.wkAskAbout.setText(about)
        views.wkAskGroup.isVisible = named
        views.wkAskMe.isVisible = known == null
        views.wkAskMeAbout.text = if (known == null) getString(R.string.wk_group_me_about) else getString(R.string.wk_group_me_is, isolated(known))
        views.wkAskMyself.isVisible = hidden != null
        views.wkAskIncognito.isVisible = hidden != null
        views.wkAskHiddenAbout.text = hidden
        views.wkAskHidden.setText(MadeUpNames.one())
        views.wkAskAnother.setOnClickListener {
            val another = MadeUpNames.one(but = views.wkAskHidden.text.toString())
            views.wkAskHidden.setText(another)
            views.wkAskHidden.setSelection(views.wkAskHidden.length())
            @Suppress("DEPRECATION") it.announceForAccessibility(another) // It is the field that has changed, and not what was pressed.
        }
        val dialog = AlertDialog.Builder(screen).setTitle(title).setView(views.root)
            .setNegativeButton(R.string.wk_cancel, null)
            .setPositiveButton(ok, null)
            .apply { if (known != null) setNeutralButton(R.string.wk_group_me_change, null) }
            .create()
        dialog.setOnShowListener {
            // Set here rather than above so that a bad answer leaves the question standing.
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = views.wkAskGroup.text.toString()
                val incognito = views.wkAskIncognito.isChecked
                val field = if (incognito) views.wkAskHidden else views.wkAskMe
                val me = if (field.isVisible) field.text.toString() else known.orEmpty()
                val bad = when { named && cleanName(name) == null -> views.wkAskGroup; cleanName(me) == null -> field; else -> null }
                if (bad == null) { dialog.dismiss(); done(name, me, incognito); return@setOnClickListener }
                bad.requestFocus()
                if (bad.text.isNotBlank()) say(GroupProblem.NO_NAME)
                // Where there was something to choose it has not come by itself, and without it nothing would seem to happen.
                else if (hidden != null) keyboard.showSoftInput(bad, 0)
            }
            val other = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            var changing = known == null
            views.wkAskHow.setOnCheckedChangeListener { _, which ->
                val incognito = which == R.id.wkAskIncognito
                views.wkAskHiddenPart.isVisible = incognito
                views.wkAskMe.isVisible = !incognito && changing
                views.wkAskMeAbout.isVisible = !incognito
                other?.isVisible = !incognito && !changing
                keyboard.hideSoftInputFromWindow(views.root.windowToken, 0)
                // What it is worth is to be seen at once, on however small a screen.
                if (incognito) views.root.post { views.root.smoothScrollTo(0, views.wkAskHow.top + views.wkAskIncognito.top) }
            }
            other?.setOnClickListener {
                changing = true
                it.isVisible = false
                views.wkAskMeAbout.setText(R.string.wk_group_me_about)
                views.wkAskMe.isVisible = true
                views.wkAskMe.setText(known)
                views.wkAskMe.setSelection(views.wkAskMe.length())
                views.wkAskMe.requestFocus()
            }
        }
        // Where there is something to choose, the keyboard would cover it. It comes when the field is touched.
        if (hidden == null && (named || known == null)) {
            (if (named) views.wkAskGroup else views.wkAskMe).requestFocus()
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        }
        dialog.showCovered(screen)
        if (stands != null) open += Open(dialog, stands)
    }

    // ---- the people in it ----

    private fun GroupRecord.isIn(number: Int) = hosting && state == GroupRecord.State.IN && person(number)?.state == PersonRecord.State.IN

    /** The host puts [number] out, with [wipe] and with the messages on their phone. */
    fun remove(groupId: String, number: Int, wipe: Boolean) {
        val name = isolated(desk.group(groupId)?.takeIf { it.isIn(number) }?.person(number)?.name ?: return)
        ask(
            getString(if (wipe) R.string.wk_group_wipe_title else R.string.wk_group_remove_title, name),
            if (wipe) getString(R.string.wk_group_wipe_about, name) else getString(R.string.wk_group_remove_about, name),
            if (wipe) R.string.wk_group_wipe else R.string.wk_group_remove, about = groupId, fits = { it.isIn(number) },
        ) { see { desk.remove(groupId, number, wipe) } }
    }

    fun takeBack(groupId: String, number: Int) = ask(
        getString(R.string.wk_group_link_back_title), getString(R.string.wk_group_link_back_about), R.string.wk_group_link_back,
        about = groupId, fits = { it.person(number)?.state == PersonRecord.State.COMING },
    ) {
        screen.work {
            // They have come in by it in this very moment, and stay.
            when (val why = desk.takeBack(groupId, number)) { null -> Unit; GroupProblem.OVER -> screen.toast(R.string.wk_group_link_back_late); else -> say(why) }
        }
    }

    /** A contact who has been asked in, and is not in it yet. Whoever has declined is only put away, and that is not asked about. */
    fun takeBack(one: Asked) {
        if (one.how == Asked.How.DECLINED) return once(one.token) { desk.takeBack(one.token) }
        ask(
            getString(R.string.wk_group_asked_back_title, isolated(one.name)), getString(R.string.wk_group_asked_back_about), R.string.wk_group_link_back,
            stands = { desk.records.value.canTakeBack(one.token) },
        ) {
            screen.work { when (val why = desk.takeBack(one.token)) { null -> Unit; GroupProblem.OVER -> screen.toast(R.string.wk_group_asked_back_late); else -> say(why) } }
        }
    }

    // ---- asking to connect ----

    /** Asks [number] to become a contact. It needs no network, but Beeswax has to be on for it ever to go. */
    fun askToConnect(groupId: String, number: Int) {
        val group = desk.group(groupId) ?: return
        val name = group.person(number)?.name.orEmpty().ifEmpty { getString(R.string.wk_group_somebody) }
        fun how() = desk.records.value.connecting(groupId, number)
        when (how()?.how) {
            Connecting.How.CAN -> ask(
                getString(R.string.wk_connect_ask_title, isolated(name)),
                listOfNotNull(getString(R.string.wk_connect_ask_about), givesAway(group, name)).joinToString("\n\n"),
                R.string.wk_connect_ask_do, danger = false, stands = { how()?.how == Connecting.How.CAN },
            ) {
                if (!walkie.on.value) screen.turnOn()
                see { desk.ask(groupId, number) }
            }
            Connecting.How.TOO_MANY -> tell(getString(R.string.wk_connect_most, GroupBook.MOST_ASKS))
            Connecting.How.LATELY -> tell(getString(R.string.wk_connect_lately))
            // They were faster by a moment.
            Connecting.How.ASKS_YOU -> allow(how()?.ask.orEmpty(), said = false)
            else -> Unit
        }
    }

    /** Allow, on a row in Messages or on the page of the group. What a contact can do was [said] beside the button, or is asked about here, as is what somebody incognito gives away by it. */
    fun allow(askId: String, said: Boolean) {
        val one = asksHere(desk.records.value).firstOrNull { it.id == askId } ?: return
        val group = desk.group(one.groupId) ?: return
        val name = whoAsks(one)
        val allow = {
            if (!walkie.on.value) screen.turnOn()
            once(askId) { desk.allow(askId).also { if (it == null) Toast.makeText(screen, getString(R.string.wk_connect_allowed, isolated(name)), Toast.LENGTH_LONG).show() } }
        }
        val away = listOfNotNull(getString(R.string.wk_connect_allow_about).takeIf { !said }, givesAway(group, name)).ifEmpty { return allow() }.joinToString("\n\n")
        ask(getString(R.string.wk_connect_allow_title, isolated(name)), away, R.string.wk_connect_allow, danger = false, stands = { desk.records.value.canAnswer(askId) }, then = allow)
    }

    /** Decline, also after Allow as long as nothing has been sent. Nothing is asked before it: they are not told, and either can ask the other another time. */
    fun refuse(askId: String) = once(askId) { desk.refuse(askId) }

    fun whoAsks(one: AskHere): String = one.from.ifEmpty { getString(R.string.wk_group_somebody) }
    private fun givesAway(group: GroupRecord, name: String) = screen.givesAway(group, name, picture = walkie.engine.pictures.mine != null)

    // ---- going, in every way there is ----

    /** Leaves it, ends it, gives up waiting for it, or takes one that is over from this phone: whichever there is to do. */
    fun part(groupId: String) {
        val group = desk.group(groupId) ?: return
        when {
            // Nothing is left of it but the line that says so.
            group.state == GroupRecord.State.WIPED -> see { desk.forget(groupId) }
            group.state != GroupRecord.State.IN ->
                ask(getString(R.string.wk_group_forget_title, nameIn(group)), getString(R.string.wk_group_forget_about), R.string.wk_group_burn_here_short, about = groupId, fits = { it.state != GroupRecord.State.IN }) {
                    see { desk.forget(groupId) }
                }
            group.hosting ->
                ask(getString(R.string.wk_group_end_title, nameIn(group)), getString(R.string.wk_group_end_about), R.string.wk_group_end_do, about = groupId, fits = { it.state == GroupRecord.State.IN }) {
                    see { desk.end(groupId) }
                }
            // There is nothing to give up any more, and the link is worth nothing to anybody.
            walkie.people.value.any { it.contact.id == groupId && it.group?.turnedDown == true } ->
                ask(getString(R.string.wk_group_forget_title, getString(R.string.wk_group_this)), getString(R.string.wk_group_forget_about), R.string.wk_group_burn_here_short, about = groupId, fits = { it.waiting }) {
                    see { desk.leave(groupId, delete = true) }
                }
            group.waiting ->
                // Let in while the question stood, there would be more to lose than it says.
                ask(getString(R.string.wk_group_give_up_title), getString(if (desk.records.value.byInvite(groupId)) R.string.wk_group_give_up_invited else R.string.wk_group_give_up_about), R.string.wk_group_give_up_do, about = groupId, fits = { it.waiting }) {
                    see { desk.leave(groupId, delete = true) }
                }
            else -> askToLeave(group)
        }
    }

    private fun askToLeave(group: GroupRecord) {
        val dp = screen.resources.displayMetrics.density
        val delete = CheckBox(screen).apply { setText(R.string.wk_group_leave_delete); textSize = 16f; minHeight = (48 * dp).toInt() }
        // Under the words, which stand as far in as this.
        val frame = FrameLayout(screen).apply { setPadding((18 * dp).toInt(), (8 * dp).toInt(), (18 * dp).toInt(), 0); addView(delete) }
        ask(getString(R.string.wk_group_leave_title, nameIn(group)), getString(R.string.wk_group_leave_about), R.string.wk_group_leave_do, about = group.id, fits = { it.state == GroupRecord.State.IN }, more = frame) {
            see { desk.leave(group.id, delete.isChecked) }
        }
    }

    /** Behind the three dots of a conversation, of a talk window and of a card. [burn] what is in it, if anything is. */
    fun showMenu(at: View, groupId: String, burn: (() -> Unit)? = null) {
        val group = desk.group(groupId) ?: return
        PopupMenu(screen, at).run {
            menu.add(0, 1, 0, R.string.wk_group_page)
            if (group.state == GroupRecord.State.IN) menu.add(0, 2, 1, if (group.muted) R.string.wk_unmute else R.string.wk_mute)
            if (burn != null) menu.add(0, 3, 2, R.string.wk_chat_burn)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> screen.openGroup(groupId)
                    2 -> see { desk.mute(groupId, !group.muted) }
                    3 -> burn?.invoke()
                }
                true
            }
            show()
        }
    }

    // ---- its picture ----

    /** Whether it is this phone's owner who says what [part] looks like. */
    fun mayPicture(part: GroupPart?) = part != null && part.hosting && part.goesOn

    /** The host's, on a tap on it: one is chosen, or the one there is goes. */
    fun showPicture(at: View, groupId: String) {
        if (walkie.pictures.value[groupId] == null) return screen.choosePicture(groupId)
        screen.menu(at, listOf(
            R.string.wk_me_choose to { screen.choosePicture(groupId) },
            R.string.wk_group_picture_remove to { setPicture(groupId, null) },
        ))
    }

    fun setPicture(groupId: String, picture: Picture?) = see { desk.picture(groupId, picture) }

    /** Lets [face] be tapped by whoever may change it, and only by them. */
    fun offerPicture(face: View, groupId: String, may: Boolean) {
        if (may == face.isClickable) return
        if (may) face.setOnClickListener { showPicture(it, groupId) } else { face.setOnClickListener(null); face.isClickable = false }
        face.isFocusable = may
        face.contentDescription = if (may) getString(R.string.wk_group_picture) else null
        face.importantForAccessibility = if (may) View.IMPORTANT_FOR_ACCESSIBILITY_YES else View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    // ---- burning ----

    /** The buttons for it while messages are being [picked]. With a person there is one. In a group it says from where they would go, and is not there if they cannot. */
    fun offerToBurn(picks: Picking, group: () -> GroupRecord?, picked: () -> List<Note>, burn: () -> Unit) {
        fun goes(how: Burning) = group().let { it.canGo(picked()) && it.burning(picked()) == how }
        picks.offer(R.drawable.wk_ic_burn, R.string.wk_burn_this, fits = { goes(Burning.BOTH) || goes(Burning.MIXED) }, what = burn)
        picks.offer(R.drawable.wk_ic_burn, R.string.wk_burn_this, R.string.wk_group_burn, { goes(Burning.EVERYBODY) }, burn)
        picks.offer(R.drawable.wk_ic_delete, R.string.wk_group_burn_here_short, R.string.wk_group_burn_here, { goes(Burning.HERE) }, burn)
    }

    /** What of [ids] can go now, after a question that says from where. [then] comes before it does. */
    fun burn(groupId: String, ids: Collection<String>, then: () -> Unit = {}) {
        val group = desk.group(groupId) ?: return
        val notes = ids.mapNotNull(walkie.notes::of).filter { !it.burned && group.canGo(listOf(it)) }
        if (notes.isEmpty()) return
        val how = group.burning(notes)
        val title = if (how == Burning.HERE) R.plurals.wk_group_burn_here_title else if (how == Burning.MIXED) R.plurals.wk_burn_these_title else R.plurals.wk_group_burn_title
        val explain = when (how) {
            Burning.HERE -> R.string.wk_group_burn_here_explain
            Burning.MIXED -> R.string.wk_group_burn_mixed_explain
            else -> R.string.wk_group_burn_explain
        }
        ask(
            screen.resources.getQuantityString(title, notes.size, notes.size), getString(explain),
            if (how == Burning.HERE) R.string.wk_group_burn_here_short else R.string.wk_burn_do, danger = false, about = groupId,
        ) {
            // The group may be over since the question, and then they would go from fewer phones than it said.
            if (desk.group(groupId)?.burning(notes) != how) burn(groupId, ids, then) else { then(); notes.forEach { walkie.burnNote(it.id) } }
        }
    }

    // ---- what they have in common ----

    /** Gone as soon as what it is about no longer [stands]. */
    private class Open(val dialog: AlertDialog, val stands: () -> Boolean)
    private val open = ArrayList<Open>()

    /** The groups have changed. A question about something that is not there any more goes. */
    fun settle() {
        open.removeAll { !it.dialog.isShowing }
        open.filter { !it.stands() }.forEach { it.dialog.dismiss() }
    }

    /** What has been asked about sending something to a group. */
    fun showUntilOver(dialog: AlertDialog, groupId: String) {
        dialog.showCovered(screen)
        if (walkie.isGroup(groupId)) open += Open(dialog) { desk.group(groupId)?.state == GroupRecord.State.IN }
    }

    /** [about] a group: the question goes with it, or as soon as it no longer [fits]. */
    private fun ask(
        title: String, explain: String, yes: Int, danger: Boolean = true, about: String? = null, fits: (GroupRecord) -> Boolean = { true },
        stands: (() -> Boolean)? = about?.let { { desk.group(it)?.let(fits) == true } }, more: FrameLayout? = null, then: () -> Unit,
    ) {
        val dialog = AlertDialog.Builder(screen).setTitle(title).setMessage(explain).apply { more?.let(::setView) }
            .setNegativeButton(R.string.wk_cancel, null)
            .setPositiveButton(yes) { _, _ -> then() }
            .create().showCovered(screen)
        if (danger) dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(screen.getColor(R.color.wk_bad))
        if (stands != null) open += Open(dialog, stands)
    }

    /** Has it done, and says why if it was not. */
    fun see(what: suspend () -> GroupProblem?) = screen.work { what()?.let { say(it) } }

    /** The same with a button that goes when it is done. Pressed twice in a row, the second press is not told that there is nothing left to do. */
    private fun once(token: String, what: suspend () -> GroupProblem?) {
        if (doing.add(token)) screen.work { try { what()?.let { say(it) } } finally { doing -= token } }
    }
    private val doing = HashSet<String>()

    /** [hosting]: it was about making one, and not about joining. */
    fun say(why: GroupProblem, hosting: Boolean = false) = tell(
        when (why) {
            GroupProblem.SHUT -> getString(R.string.wk_group_shut)
            GroupProblem.LATER -> getString(R.string.wk_group_later)
            GroupProblem.NOT_SAVED -> getString(R.string.wk_group_not_saved)
            GroupProblem.NO_NAME, GroupProblem.NO_OWN_NAME -> getString(R.string.wk_group_bad_name)
            GroupProblem.TOO_MANY -> if (hosting) getString(R.string.wk_group_most_hosted, GroupBook.MOST_HOSTED) else getString(R.string.wk_group_most_joined, GroupBook.MOST_JOINED)
            GroupProblem.EXPIRED -> getString(R.string.wk_group_expired)
            GroupProblem.OWN -> getString(R.string.wk_group_own)
            GroupProblem.ALREADY_IN -> getString(R.string.wk_group_already_in)
            GroupProblem.ALREADY_USED -> getString(R.string.wk_group_already_used)
            GroupProblem.FULL -> getString(R.string.wk_group_full, GroupBook.MOST_PEOPLE)
            GroupProblem.NO_NETWORK -> getString(if (walkie.torState.value is TorState.NoNetwork) R.string.wk_no_network else R.string.wk_invite_failed)
            // It never gets this far: see [WalkieActivity.consider].
            GroupProblem.OF_CONTACT -> getString(R.string.wk_bad_invite)
            GroupProblem.OVER, GroupProblem.GOES_ON -> getString(R.string.wk_group_changed)
        },
    )

    /** Android cuts off a word that goes away by itself after two lines. What is longer stays until somebody has read it. */
    private fun tell(words: String) {
        if (words.length <= TWO_LINES) Toast.makeText(screen, words, Toast.LENGTH_LONG).show()
        else screen.whenOpen { AlertDialog.Builder(screen).setMessage(words).setPositiveButton(R.string.wk_ok, null).create().showCovered(screen) }
    }

    private companion object {
        /** So many letters fit, with somewhat larger writing as well. */
        const val TWO_LINES = 60
    }
}
