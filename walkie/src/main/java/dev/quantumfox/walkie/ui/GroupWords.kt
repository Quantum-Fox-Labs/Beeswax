package dev.quantumfox.walkie.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.BidiFormatter
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.ReplacementSpan
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.core.Asked
import dev.quantumfox.walkie.core.Connecting
import dev.quantumfox.walkie.core.Contact
import dev.quantumfox.walkie.core.ContactState
import dev.quantumfox.walkie.core.Cut
import dev.quantumfox.walkie.core.Doing
import dev.quantumfox.walkie.core.GroupBook
import dev.quantumfox.walkie.core.GroupPart
import dev.quantumfox.walkie.core.GroupRecord
import dev.quantumfox.walkie.core.InviteHere
import dev.quantumfox.walkie.core.LinkStatus
import dev.quantumfox.walkie.core.Note
import dev.quantumfox.walkie.core.Standing
import dev.quantumfox.walkie.core.Talker
import dev.quantumfox.walkie.core.having
import dev.quantumfox.walkie.core.mayLack
import dev.quantumfox.walkie.core.waitsFor

// What more than one page says of a group.

/** A name that somebody else has chosen, to stand among other words. It may be written from right to left, and is not to turn them around. */
internal fun isolated(name: String): String = BidiFormatter.getInstance().unicodeWrap(name)

/** A person's, or a group's. That one is not known before its host has said it. */
internal fun Context.nameOf(s: ContactState): String = if (s.group == null) s.contact.name else nameOf(s.group.record)
internal fun Context.nameOf(group: GroupRecord): String = group.name.ifEmpty { getString(R.string.wk_group) }

/** Who said it, in a group. */
internal fun Context.speakerOf(note: Note): String = if (note.mine) getString(R.string.wk_note_you) else note.from.ifEmpty { getString(R.string.wk_group_somebody) }

internal fun Context.nameOf(one: Talker): String = one.name.ifEmpty { getString(R.string.wk_group_somebody) }

/** The hat and the glasses, as large as the letters beside them. What it stands in the place of is what a screen reader says. */
private class IncognitoMark(context: Context, ink: Int) : ReplacementSpan() {
    private val icon = ContextCompat.getDrawable(context, R.drawable.wk_ic_incognito)!!.mutate().apply { setTint(ink) }
    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, metrics: Paint.FontMetricsInt?): Int {
        metrics?.let(paint::getFontMetricsInt)
        return (paint.textSize * 1.25f).toInt()
    }
    override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
        val size = getSize(paint, text, start, end, null)
        icon.setBounds(0, 0, size, size)
        canvas.save()
        // In the middle of a capital letter.
        canvas.translate(x, y - paint.textSize * .36f - size / 2f)
        icon.draw(canvas)
        canvas.restore()
    }
}

/** What stands beside whoever is incognito, in this view: the mark, and the word if it is to be [long]. */
internal fun TextView.incognito(ink: Int = currentTextColor, long: Boolean = true): CharSequence {
    val word = context.getString(R.string.wk_incognito)
    val all = SpannableString(if (long) "  $word" else word)
    all.setSpan(IncognitoMark(context, ink), 0, if (long) 1 else word.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    all.setSpan(ForegroundColorSpan(ink), 0, all.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    if (long) all.setSpan(RelativeSizeSpan(.88f), 0, all.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    return all
}

/** [name], as it is, or if they are [incognito] with that beside it, and as short as it has to be for both to fit into [room]. [long]: as in [TextView.incognito]. */
internal fun TextView.named(name: String, incognito: Boolean, room: Int, ink: Int = currentTextColor, long: Boolean = true): CharSequence {
    if (!incognito) return name
    val beside = TextUtils.concat(if (long) "  " else " ", incognito(ink, long))
    return TextUtils.concat(isolated(cut(name, paint, (room - Layout.getDesiredWidth(beside, paint)).coerceAtLeast(room / 3f))), beside)
}

/** That this phone's owner is incognito in [group], and as whom, where they are about to say something there. */
internal fun TextView.showIncognito(group: GroupRecord) {
    isVisible = group.incognito && group.state == GroupRecord.State.IN
    if (!isVisible) return
    val words = context.getString(R.string.wk_incognito_you, isolated(group.me?.name.orEmpty()))
    // Only if it is another: a screen reader may be reading it.
    if (tag != words) { tag = words; text = TextUtils.concat(SpannableString(" ").apply { setSpan(IncognitoMark(context, currentTextColor), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }, " ", words) }
}

/** That [who], which is not empty, are speaking at this moment: whoever began first, and how many more. With a [paint] the name is as short as it has to be for all of it to fit into [room]. */
internal fun Context.talkingOf(who: List<Talker>, paint: TextPaint? = null, room: Int = 0): String {
    val name = nameOf(who.first())
    return talkingOf(who, isolated(if (paint == null) name else cut(name, paint, room - paint.measureText(talkingOf(who, "")))))
}
private fun Context.talkingOf(who: List<Talker>, name: String) = if (who.size == 1) getString(R.string.wk_group_is_talking, name) else getString(R.string.wk_group_are_talking, name, who.size - 1)

/** The same in this view, and whether whoever is named there is incognito. */
internal fun TextView.talking(who: List<Talker>, room: Int): CharSequence {
    val first = who.first()
    if (!first.incognito) return context.talkingOf(who, paint, room)
    val left = room - paint.measureText(context.talkingOf(who, "")).toInt()
    val name = context.nameOf(first)
    // Without the word if there is no room for it beside a good part of the name.
    val long = left - Layout.getDesiredWidth(TextUtils.concat("  ", incognito()), paint) >= minOf(paint.measureText(name), left / 2f)
    return TextUtils.expandTemplate(context.talkingOf(who, "^1"), named(name, true, left, long = long))
}

/** The same to be read out. */
internal fun Context.talkingAloud(who: List<Talker>): String = who.first().let { talkingOf(who, if (it.incognito) getString(R.string.wk_incognito_is, isolated(nameOf(it))) else isolated(nameOf(it))) }

/** A name for a row, no wider than [room], or a long one would leave nothing of the words around it. */
internal fun cut(name: String, paint: TextPaint, room: Float): String = TextUtils.ellipsize(name, paint, room, TextUtils.TruncateAt.END).toString().ifEmpty { name }

/** For a screen reader, about those who have just begun. Not while this phone's own microphone is on: it would be sent along. */
@Suppress("DEPRECATION") // Nothing on the page need have changed its words, and there is no other way for that.
internal fun View.sayTalking(who: List<Talker>, micOpen: Boolean) { if (who.isNotEmpty() && !micOpen) announceForAccessibility(context.talkingAloud(who)) }

/** The same where it is not to be seen otherwise that this one is muted. */
internal fun Context.standingOrMuted(part: GroupPart, status: LinkStatus, away: Boolean): String = afterMuted(part, standingOf(part, status, away))

/** [words] about a group, and before them that it is muted: at the end that would be cut off on a narrow phone. */
internal fun Context.afterMuted(part: GroupPart, words: String): String =
    listOfNotNull(getString(R.string.wk_muted).takeIf { part.record.muted && part.goesOn }, words).joinToString(" · ")

/** Under the name of a group. [away]: its host has been for a while; see [dev.quantumfox.walkie.Walkie.hostsAway]. */
internal fun Context.standingOf(part: GroupPart, status: LinkStatus = LinkStatus.OFF, away: Boolean = false): String {
    val people = part.record.present.size
    return when (part.standing) {
        Standing.HOSTING -> when {
            status == LinkStatus.OFF -> getString(R.string.wk_status_off)
            status == LinkStatus.WAITING_FOR_NETWORK -> getString(R.string.wk_status_no_network)
            people <= 1 -> getString(R.string.wk_group_alone)
            // With the host, who is one of the people as well.
            else -> getString(R.string.wk_group_online, part.there.size + 1, people)
        }
        Standing.HERE -> resources.getQuantityString(R.plurals.wk_group_here, people, people)
        else -> getString(
            when (part.standing) {
                Standing.HOST_AWAY -> if (away) R.string.wk_group_host_off else R.string.wk_status_connecting
                Standing.WAITING -> R.string.wk_group_waiting
                // It asks for another way in by itself.
                Standing.NOT_LET_IN -> if (part.invited) R.string.wk_group_waiting else R.string.wk_group_not_let_in
                Standing.TURNED_AWAY -> R.string.wk_group_turned_away
                Standing.NO_NETWORK -> R.string.wk_status_no_network
                Standing.OUT -> R.string.wk_group_out_short
                Standing.ENDED -> R.string.wk_group_ended_short
                Standing.WIPED -> R.string.wk_group_wiped_short
                else -> R.string.wk_status_off
            },
        )
    }
}

/** What there is to do about it. */
internal enum class GroupStep { ADD, LEAVE, REMOVE }

/** Something about a group that has to be said at length. */
internal class GroupNotice(val words: Int, val step: GroupStep? = null)

/** That this phone reaches nobody, and that what is sent waits. Null if it does, or while there is nobody else to send it to. */
internal fun cutOf(part: GroupPart): Int? = when {
    part.cut == null || part.hosting && part.record.present.size <= 1 -> null
    // What they send goes only if they are let in.
    part.waits -> waitingOf(part)
    part.cut == Cut.OFF -> R.string.wk_group_off_about
    else -> R.string.wk_no_network
}

/** Of one who has yet to be let in. */
private fun waitingOf(part: GroupPart): Int =
    if (part.invited) R.string.wk_group_waiting_invited else if (part.held) R.string.wk_group_waiting_held else R.string.wk_group_waiting_about

internal fun noticeOf(part: GroupPart, away: Boolean): GroupNotice? = when (part.standing) {
    Standing.HOSTING -> when {
        part.full -> GroupNotice(R.string.wk_group_full_here)
        part.record.present.size <= 1 -> GroupNotice(R.string.wk_group_alone_about, GroupStep.ADD)
        else -> cutOf(part)?.let { GroupNotice(it) }
    }
    Standing.HERE -> if (part.fullHere) GroupNotice(R.string.wk_group_full_joined) else if (part.full) GroupNotice(R.string.wk_group_host_full) else null
    Standing.HOST_AWAY -> if (away) GroupNotice(R.string.wk_group_host_off_about) else null
    Standing.WAITING -> GroupNotice(waitingOf(part))
    Standing.NOT_LET_IN -> if (part.turnedDown) GroupNotice(R.string.wk_group_not_let_in_about, GroupStep.REMOVE) else GroupNotice(R.string.wk_group_not_let_in_invited)
    Standing.TURNED_AWAY -> GroupNotice(R.string.wk_group_turned_away_about, GroupStep.LEAVE)
    Standing.OFF, Standing.NO_NETWORK -> (if (part.waits) waitingOf(part) else cutOf(part))?.let { GroupNotice(it) }
    Standing.OUT -> GroupNotice(R.string.wk_group_out, GroupStep.REMOVE)
    Standing.ENDED -> GroupNotice(if (part.hosting) R.string.wk_group_ended_mine else R.string.wk_group_ended_about, GroupStep.REMOVE)
    Standing.WIPED -> GroupNotice(R.string.wk_group_wiped_about, GroupStep.REMOVE)
}

/** Under "Sam invites you to Hiking", once there is something to say. [from] has been [isolated]. */
internal fun Context.wordsOf(invite: InviteHere, from: String): String? = when (invite.how) {
    InviteHere.How.OPEN -> null
    InviteHere.How.FULL -> getString(R.string.wk_group_invite_full)
    InviteHere.How.TOO_MANY -> getString(R.string.wk_group_most_joined, GroupBook.MOST_JOINED)
    InviteHere.How.JOINING -> getString(R.string.wk_group_invite_joining, from)
    InviteHere.How.LAPSED -> getString(R.string.wk_group_invite_lapsed, from)
    InviteHere.How.CLOSED -> getString(R.string.wk_group_invite_closed)
    InviteHere.How.TAKEN_BACK -> getString(R.string.wk_group_invite_taken_back, from)
    InviteHere.How.ALREADY_IN -> getString(R.string.wk_group_invite_already_in)
}

/** On the host's page: how it stands with somebody who has been asked in. */
internal fun wordsOf(how: Asked.How) = when (how) {
    Asked.How.NOT_TOLD -> R.string.wk_group_asked_not_told
    Asked.How.NEEDS_NEWER -> R.string.wk_group_asked_needs_newer
    Asked.How.WAITING -> R.string.wk_group_asked_waiting
    Asked.How.COMING -> R.string.wk_group_asked_coming
    Asked.How.DECLINED -> R.string.wk_group_asked_declined
}

/** Beside somebody in a group: how it stands with connecting. Null where there is nothing to say. */
internal fun wordsOf(now: Connecting): Int? = when (now.how) {
    Connecting.How.CAN, Connecting.How.TOO_MANY, Connecting.How.LATELY -> null
    Connecting.How.ASKED -> R.string.wk_connect_asked
    Connecting.How.ASKS_YOU -> R.string.wk_connect_asks_you
    Connecting.How.WAITING -> if (now.ask.isEmpty()) R.string.wk_connect_waiting else R.string.wk_connect_not_sent
    Connecting.How.CONNECTED -> R.string.wk_connect_done
}

/** In the menu of their row. */
internal fun wordsOf(what: Doing): Int = when (what) {
    Doing.ASK -> R.string.wk_connect_ask
    Doing.ALLOW -> R.string.wk_connect_allow_menu
    Doing.DECLINE -> R.string.wk_connect_decline_menu
    Doing.REMOVE -> R.string.wk_group_remove
    Doing.WIPE -> R.string.wk_group_wipe
}

/** What becoming a contact of [name] gives away of somebody who is incognito in [group], to be known before. Null for whoever is there as themselves. [picture]: they have one. */
internal fun Context.givesAway(group: GroupRecord, name: String, picture: Boolean): String? =
    if (!group.incognito) null
    else getString(if (picture) R.string.wk_connect_incognito else R.string.wk_connect_incognito_no_picture, isolated(name), isolated(group.me?.name.orEmpty()))

/** Of a contact that came about in a group, until the two phones have met: for whom it waits. Null for any other. */
internal fun Context.waitingOf(contact: Contact): String? = contact.waitsFor?.let {
    if (it.group.isEmpty()) getString(R.string.wk_connect_waits_for, isolated(it.name)) else getString(R.string.wk_connect_waits_for_in, isolated(it.name), isolated(it.group))
}

/** How far one's own message has got: [all] the way, or not. [short] where that is worth more than a tick. */
internal class Got(val all: Boolean, val words: String, val short: String? = null)

/** Null where nobody who is still there was to have it. */
internal fun Context.gotOf(group: GroupRecord, note: Note): Got? = when {
    !group.hosting -> when {
        // All that is known: the host's phone does not say who else has it.
        note.delivered -> Got(true, getString(R.string.wk_group_got_host))
        group.state != GroupRecord.State.IN -> getString(R.string.wk_group_got_never).let { Got(false, it, it) }
        else -> Got(false, getString(R.string.wk_group_got_not))
    }
    note.seq == 0L -> Got(false, getString(R.string.wk_group_got_turn))
    else -> {
        val having = group.having(note)
        when {
            having != null && having.have < having.of -> getString(R.string.wk_group_got_some, having.have, having.of).let { Got(false, it, it) }
            group.mayLack(note) -> Got(false, getString(R.string.wk_group_got_missed))
            else -> having?.let { Got(true, getString(R.string.wk_group_got_all)) }
        }
    }
}
