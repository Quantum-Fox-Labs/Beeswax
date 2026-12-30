package dev.quantumfox.walkie.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// What the screens see of a group. It is worked out anew from what GroupBook, GroupHall and the
// engine say, and nothing here is kept.

/** How it stands between this phone and a group. */
enum class Standing {
    /** One's own, and it goes on, whoever is there: [GroupPart.there]. */
    HOSTING,
    /** The host's phone is on the line. */
    HERE,
    /** It is not there just now and is being called. What is sent goes when it is back. For some seconds after every start as well. */
    HOST_AWAY,
    /** Joined with a link, and the host has never been reached. What is said meanwhile goes when it is, and is gone if it never is. */
    WAITING,
    /** The same, but the link was turned down: it is too old, was taken back, or somebody else has used it. The group goes by itself a day after it was made, or, incognito and through the door already, a day after it was turned down first. */
    NOT_LET_IN,
    /** The host's phone turns this one away, though it was in. Its owner may have been removed more than thirty days ago and never have heard of it. */
    TURNED_AWAY,
    /** This phone is off, or has no network, so nobody knows about the host's. */
    OFF, NO_NETWORK,
    /** Removed, or left by oneself. All that was said can be read, and nothing more comes or goes. */
    OUT,
    /** By its host, for everybody. As [OUT]. */
    ENDED,
    /** The host has removed this phone's owner, and the messages here with them. Only the line that says so is left. */
    WIPED,
}

/** What keeps this phone from reaching anybody, once that is certain: Beeswax is OFF, or there is NO_NETWORK. Not that Tor is still starting, as for some seconds after every start. */
enum class Cut { OFF, NO_NETWORK }

/** What there is to a group besides the [ContactState] that carries it. */
data class GroupPart(
    val record: GroupRecord,
    val standing: Standing,
    /** On the host's phone: the numbers of those who are on the line. Nobody else knows who is there. */
    val there: Set<Int> = emptySet(),
    /** On the host's phone: links that have been given out and not been used. Each holds a place. Not of those who were invited: see [askedInto]. */
    val waysIn: List<WayIn> = emptyList(),
    /** On the host's phone: those who are out and have not answered. Whether they know is not known, so all there is to say is "No answer yet". */
    val unanswered: List<Unanswered> = emptyList(),
    /** Who else is speaking at this moment, by number; see [GroupHall.Now]. */
    val talking: List<Int> = emptyList(),
    /** The host's phone has no room for more, so what is sent waits. */
    val full: Boolean = false,
    /** While [Standing.WAITING] or [Standing.NOT_LET_IN]: it was a contact who asked in, and no link. If this way in comes to nothing the contact's phone is asked for another by itself. */
    val invited: Boolean = false,
    /** While waiting: through the door already, so the way in does not run out by itself; see [GroupRecords.holds]. */
    val held: Boolean = false,
    /** By number: how it stands with asking them to connect. Whoever is not in it cannot be asked, and nothing is to be said about that. */
    val connects: Map<Int, Connecting> = emptyMap(),
    /** This phone is off, or has no network. */
    val offline: Boolean = false,
    /** The same once that is certain, and which of the two. */
    val cut: Cut? = null,
    /** This phone has no room for more, so nothing comes. Of one's own group [full] says it. */
    val fullHere: Boolean = false,
) {
    /** [link] is what is given to somebody, as text or as a QR code. */
    data class WayIn(val number: Int, val link: String, val expiresAt: Long) {
        internal constructor(link: Contact) : this(link.number, link.invite.encodeForGroup(), link.inviteExpiresAt)
        override fun toString() = "WayIn"
    }
    /** [wiped]: with the messages on their phone, if they come by. */
    data class Unanswered(val person: PersonRecord, val wiped: Boolean)

    val hosting get() = record.hosting
    /** Something can be said there. */
    val goesOn get() = record.state == GroupRecord.State.IN
    /** Somebody else is there now: on the host's phone one of the others, and elsewhere the host, without whom nobody hears anything. */
    val active get() = standing == Standing.HERE || standing == Standing.HOSTING && there.isNotEmpty()
    /** How many more can be let in. */
    val places get() = GroupBook.MOST_PEOPLE - record.people.count { it.state != PersonRecord.State.OUT }

    /** The link was turned down and no other is asked for by itself, so there is nothing left but to put it away. */
    val turnedDown get() = standing == Standing.NOT_LET_IN && !invited
    /** The host has yet to let this phone's owner in. That is known with this phone off as well, but not whether the link has been turned down since. */
    val waits get() = record.waiting && standing != Standing.NOT_LET_IN
    /** This phone's owner is not in it, or not yet, or it is over. In a list that says more than what was said there last. */
    val apart get() = waits || when (standing) {
        Standing.WAITING, Standing.NOT_LET_IN, Standing.TURNED_AWAY, Standing.OUT, Standing.ENDED, Standing.WIPED -> true
        Standing.HOSTING, Standing.HERE, Standing.HOST_AWAY, Standing.OFF, Standing.NO_NETWORK -> false
    }

    override fun toString() = "GroupPart($standing)"
}

/** What has come of a link that was on the screen and is not one of [GroupPart.waysIn] any more. COMING: somebody is through the door by it, and has yet to say who they are. */
enum class LinkEnd { COMING, IN, RAN_OUT, TAKEN_BACK }

/** Of the one with this [number]. [expiresAt] is null if that is not known any more, as after the screen was closed in between. */
fun GroupPart.endOf(number: Int, expiresAt: Long?, now: Long): LinkEnd {
    val person = record.person(number)
    return when {
        person?.state == PersonRecord.State.COMING -> LinkEnd.COMING
        person?.state == PersonRecord.State.IN -> LinkEnd.IN
        // Whoever has a name was in it, and is out again.
        goesOn && person?.name.isNullOrEmpty() && (expiresAt == null || now >= expiresAt) -> LinkEnd.RAN_OUT
        else -> LinkEnd.TAKEN_BACK
    }
}

/**
 * The groups, as the screens have people: [lines] is what the engine says of the links, and [now] what the hall says. The [Contact] in
 * each is made up for this and is nobody: it has the group's id and name, and no address and no key. [cut]: this phone reaches nobody.
 */
fun groupStates(records: GroupRecords, lines: List<ContactState>, now: Map<String, GroupHall.Now>, cut: Cut? = null): List<ContactState> {
    if (records.groups.isEmpty()) return emptyList()
    val states = lines.associateBy { it.contact.id }
    return records.groups.map { group ->
        val links = records.links.filter { it.group == group.id }
        val open = links.filter { it.parting == Parting.NONE }
        val line = states[group.id].takeIf { !group.hosting && open.isNotEmpty() }
        val there = if (!group.hosting) emptySet() else open.filter { states[it.id]?.status == LinkStatus.CONNECTED && group.person(it.number)?.state == PersonRecord.State.IN }.mapTo(HashSet()) { it.number }
        // The best there is of the lines to one's own. While nobody else is in it there is none, and that does not make this phone one that is off.
        val status = when {
            !group.hosting -> line?.status ?: LinkStatus.OFF
            open.isEmpty() && group.state == GroupRecord.State.IN -> when (cut) { null -> LinkStatus.INVITE_OPEN; Cut.OFF -> LinkStatus.OFF; Cut.NO_NETWORK -> LinkStatus.WAITING_FOR_NETWORK }
            else -> LIKELY.firstOrNull { s -> open.any { states[it.id]?.status == s } } ?: LinkStatus.OFF
        }
        val part = GroupPart(
            group, standing(group, line?.status ?: LinkStatus.OFF), there,
            if (!group.hosting) emptyList() else open.filter { !it.met && records.invitesOut.none { i -> i.linkId == it.id } && group.person(it.number)?.state == PersonRecord.State.COMING }.map { GroupPart.WayIn(it) },
            if (!group.hosting) emptyList() else links.filter { it.parting != Parting.NONE }
                .mapNotNull { link -> group.person(link.number)?.let { GroupPart.Unanswered(it, link.parting == Parting.WIPED_OR_LEFT) } },
            now[group.id]?.talking.orEmpty(), now[group.id]?.full == true,
            records.byInvite(group.id), open.any(records::holds),
            group.present.mapNotNull { person -> records.connecting(group, person.number)?.let { person.number to it } }.toMap(),
            offline = status == LinkStatus.OFF || status == LinkStatus.WAITING_FOR_NETWORK, cut = cut, fullHere = now[group.id]?.fullHere == true,
        )
        ContactState(
            Contact(group.id, group.name, if (group.hosting) Role.HOST else Role.CALLER, "", null, ByteArray(0), met = true, muted = group.muted, quality = group.quality, group = group.id),
            status,
            line?.delayMs, line?.quiet == true, part,
        )
    }
}
private val LIKELY = listOf(LinkStatus.CONNECTED, LinkStatus.CONNECTING, LinkStatus.RETRYING, LinkStatus.INVITE_OPEN, LinkStatus.WAITING_FOR_NETWORK)

private fun standing(group: GroupRecord, line: LinkStatus) = when (group.state) {
    GroupRecord.State.OUT -> Standing.OUT
    GroupRecord.State.ENDED -> Standing.ENDED
    GroupRecord.State.WIPED -> Standing.WIPED
    GroupRecord.State.IN -> when {
        group.hosting -> Standing.HOSTING
        line == LinkStatus.OFF -> Standing.OFF
        line == LinkStatus.WAITING_FOR_NETWORK -> Standing.NO_NETWORK
        line == LinkStatus.REFUSED -> if (group.waiting) Standing.NOT_LET_IN else Standing.TURNED_AWAY
        // On the line, and the host has yet to say what the group is.
        group.waiting -> Standing.WAITING
        line == LinkStatus.CONNECTED -> Standing.HERE
        else -> Standing.HOST_AWAY
    }
}

// ---- invites ----

/** On the host's phone: a contact who has been asked into a group and is not in it, see [askedInto]. [name] is what they are called here. */
data class Asked(val token: String, val contactId: String, val name: String, val how: How) {
    enum class How {
        /** It goes when both phones are next there. */
        NOT_TOLD,
        /** The same, but they are there, and their version does not know of groups. It goes once it does. */
        NEEDS_NEWER,
        /** It is on their phone, for as long as they like. */
        WAITING,
        /** They have pressed Join, and hold a place. */
        COMING,
        /** Until it is put away, or they are asked again. */
        DECLINED,
    }
    override fun toString() = "Asked($how)"
}

/** Everybody who has been asked into [groupId] and is not in it, in the order in which they were. Each can be taken back: [GroupDesk.takeBack]. */
fun askedInto(groupId: String, records: GroupRecords, contacts: List<ContactState>): List<Asked> = records.invitesOut.filter { it.group == groupId }.mapNotNull { invite ->
    val contact = contacts.firstOrNull { it.contact.id == invite.contactId } ?: return@mapNotNull null
    Asked(invite.token, invite.contactId, contact.contact.name, when (invite.state) {
        InviteOut.State.UNSENT -> if (contact.status == LinkStatus.CONNECTED && contact.knowsGroups == false) Asked.How.NEEDS_NEWER else Asked.How.NOT_TOLD
        InviteOut.State.WAITING -> Asked.How.WAITING
        InviteOut.State.LETTING_IN -> Asked.How.COMING
        InviteOut.State.DECLINED -> Asked.How.DECLINED
        InviteOut.State.DONE, InviteOut.State.TAKEN_BACK -> return@mapNotNull null
    })
}

/** A contact in the list of those who can be asked into a group. */
data class Askable(val contactId: String, val name: String, val why: Why?) {
    /** Why not. IN: only of those who came by an invite and as themselves, for of the others nobody knows who they are. ASKED: and has not said no. */
    enum class Why { IN, ASKED }
    override fun toString() = "Askable($why)"
}

/** All contacts there has ever been a line to, in their order. */
fun askable(groupId: String, records: GroupRecords, contacts: List<ContactState>): List<Askable> = contacts.filter { it.contact.met && it.group == null }.map { state ->
    val id = state.contact.id
    Askable(id, state.contact.name, when {
        records.isIn(groupId, id) -> Askable.Why.IN
        records.invitesOut.any { it.group == groupId && it.contactId == id && it.open } -> Askable.Why.ASKED
        else -> null
    })
}
/** Whether there is anything left to take back with [GroupDesk.takeBack], other than to put somebody away who has declined. */
fun GroupRecords.canTakeBack(token: String): Boolean = invitesOut.any { it.token == token && it.open }
private val InviteOut.open get() = state == InviteOut.State.UNSENT || state == InviteOut.State.WAITING || state == InviteOut.State.LETTING_IN

/** An invite in Messages: a row of its own at its place by [at]. [from] is what the contact is called here, and [groupName] the group on their phone. */
data class InviteHere(
    val token: String, val contactId: String, val from: String, val groupName: String, val at: Long, val how: How,
    /** The red number counts it: until this row has been before somebody's eyes, and once more if something has come of it since that they have to know. */
    val counts: Boolean,
) {
    enum class How {
        /** With Join and Decline, as are the next two. */
        OPEN,
        /** Join was pressed, and there was no place just then. */
        FULL,
        /** The same, and it was this phone that is in too many. */
        TOO_MANY,
        /** Join was pressed, and it waits for the host's phone. It can still be declined. */
        JOINING,
        /** As JOINING, but there was a way in already, and this phone and the host's did not meet for a day. */
        LAPSED,
        /** Join was pressed, and it is not open any more. As with the next two, all there is to do is to put it away: [GroupDesk.decline]. */
        CLOSED,
        /** The same: by its host, who took it back or ended the group. */
        TAKEN_BACK,
        /** Join was pressed, and this phone is in that group by another way. */
        ALREADY_IN,
    }
    /** Whether Join is offered. */
    val open get() = how == How.OPEN || how == How.FULL || how == How.TOO_MANY
    /** Whether nothing comes of it any more. */
    val over get() = how == How.CLOSED || how == How.TAKEN_BACK || how == How.ALREADY_IN
    override fun toString() = "InviteHere($how)"
}

/** What contacts have asked this phone's owner into, oldest first. Once there is a group for one, that is shown and this is not: see [GroupPart.invited]. */
fun invitesHere(records: GroupRecords, contacts: List<ContactState>): List<InviteHere> {
    if (records.invitesIn.isEmpty()) return emptyList()
    val names = contacts.associate { it.contact.id to it.contact.name }
    return records.invitesIn.filter { it.state != InviteIn.State.DECLINED && it.linkId.isEmpty() }.mapNotNull {
        val how = when (it.state) {
            InviteIn.State.JOINING -> if (it.news == InviteIn.News.LAPSED) InviteHere.How.LAPSED else InviteHere.How.JOINING
            InviteIn.State.OVER -> if (records.isOpen(it)) InviteHere.How.OPEN else when (it.news) { InviteIn.News.ALREADY_IN, InviteIn.News.ALREADY_INCOGNITO -> InviteHere.How.ALREADY_IN; InviteIn.News.TAKEN_BACK -> InviteHere.How.TAKEN_BACK; else -> InviteHere.How.CLOSED }
            else -> when (it.news) { InviteIn.News.FULL -> InviteHere.How.FULL; InviteIn.News.TOO_MANY -> InviteHere.How.TOO_MANY; else -> InviteHere.How.OPEN }
        }
        InviteHere(it.token, it.contactId, names[it.contactId] ?: return@mapNotNull null, it.groupName, it.at, how, counts = !it.seen)
    }.sortedBy { it.at }
}

/** Whether Join can be pressed on [token], one of [invitesHere]. */
fun GroupRecords.canJoin(token: String): Boolean = invitesIn.any { it.token == token && isOpen(it) }

/** Whether it was a contact who asked this phone's owner into [groupId], and the host has yet to be reached. */
fun GroupRecords.byInvite(groupId: String): Boolean = invitesIn.any { it.linkId == groupId }

// ---- asking to connect ----

/** How it stands between this phone's owner and somebody else of a group. [ask]: with ASKS_YOU the question, for [GroupDesk.allow] and [GroupDesk.refuse]. With WAITING too, as long as nothing has been sent. */
data class Connecting(val how: How, val ask: String = "") {
    enum class How {
        /** "Ask to connect": [GroupDesk.ask]. */
        CAN,
        /** "Asked to connect". That is all anybody can know until there is a contact, also if they have declined. It goes by itself after [GroupBook.ASK_FOR_MS]. */
        ASKED,
        /** They have asked, and it is a row in Messages as well, see [asksHere]. */
        ASKS_YOU,
        /** Allowed, and now it is for their phone to call. */
        WAITING,
        /** There is a contact by it since these last days. */
        CONNECTED,
        /** There was one, and it is gone. They can be asked again, but not in the same week: [GroupBook.ASK_FOR_MS]. */
        LATELY,
        /** They could be asked if there were not [GroupBook.MOST_ASKS] open in this group already. */
        TOO_MANY,
    }
    override fun toString() = "Connecting($how)"
}

/** Null if there is nothing to it: oneself, or somebody who is gone, or the host does not want it. */
internal fun GroupRecords.connecting(group: GroupRecord, number: Int): Connecting? {
    val me = group.myNumber
    if (group.state != GroupRecord.State.IN || me == 0 || number == me || group.present.none { it.number == number }) return null
    val all = asks.filter { it.group == group.id && it.state != AskRecord.State.CLOSED && it.state != AskRecord.State.NOT_POSSIBLE }
    val mine = all.filter { it.from == me && it.to == number }
    val theirs = all.filter { it.from == number && it.to == me }
    val asked = theirs.firstOrNull { it.state == AskRecord.State.ASKED }.takeIf { mine.none { it.open } }
    return when {
        theirs.any { it.state == AskRecord.State.ALLOWING || it.contactId.isNotEmpty() } -> Connecting(Connecting.How.WAITING, theirs.firstOrNull { it.state == AskRecord.State.ALLOWING }?.id.orEmpty())
        // They would not ask if they still had the contact there may be here.
        asked != null && group.mayAsk -> Connecting(Connecting.How.ASKS_YOU, asked.id)
        (mine + theirs).any { it.met } -> Connecting(Connecting.How.CONNECTED)
        !group.mayAsk -> null
        mine.any { it.open } -> Connecting(Connecting.How.ASKED)
        mine.any { it.state == AskRecord.State.DONE } -> Connecting(Connecting.How.LATELY)
        else -> Connecting(if (all.count { it.from == me && it.open } >= GroupBook.MOST_ASKS) Connecting.How.TOO_MANY else Connecting.How.CAN)
    }
}

/** What can be done about somebody on the page of a group, in the order in which it is offered. */
enum class Doing { ASK, ALLOW, DECLINE, REMOVE, WIPE }

/**
 * For [number], who is in it. Empty: nothing, so nothing is offered. ASK is there with [Connecting.How.TOO_MANY] and LATELY as well, to say why not just now. What was allowed
 * without a network can still be declined. With one there is a contact in a moment, which can be removed.
 */
fun GroupPart.doing(number: Int): List<Doing> = when (connects[number]?.how) {
    Connecting.How.CAN, Connecting.How.TOO_MANY, Connecting.How.LATELY -> listOf(Doing.ASK)
    Connecting.How.ASKS_YOU -> listOf(Doing.ALLOW, Doing.DECLINE)
    Connecting.How.WAITING -> if (offline && connects[number]?.ask != "") listOf(Doing.DECLINE) else emptyList()
    Connecting.How.ASKED, Connecting.How.CONNECTED, null -> emptyList()
} + if (hosting && number != record.myNumber) listOf(Doing.REMOVE, Doing.WIPE) else emptyList()

/** How it stands between this phone's owner and [number] of [groupId] at this moment; see [Connecting]. */
fun GroupRecords.connecting(groupId: String, number: Int): Connecting? = group(groupId)?.let { connecting(it, number) }

/** Somebody of a group who asks to connect, a row in Messages at its place by [at], with Allow and Decline: "[from], in [groupName], asks to connect". */
data class AskHere(
    val id: String, val groupId: String, val from: String, val groupName: String, val at: Long,
    /** Whoever asks is incognito there, and is to have the mark. */
    val incognito: Boolean,
    /** This phone's owner is. Then it is said before they allow it what a contact sees of them. */
    val youIncognito: Boolean,
    /** The red number counts it, until its row has been before somebody's eyes. */
    val counts: Boolean,
) {
    override fun toString() = "AskHere"
}

/** Who asks this phone's owner to connect and has no answer, oldest first. */
fun asksHere(records: GroupRecords): List<AskHere> = records.asks.filter { it.state == AskRecord.State.ASKED }.mapNotNull { ask ->
    val group = records.group(ask.group)?.takeIf { it.state == GroupRecord.State.IN && it.myNumber == ask.to } ?: return@mapNotNull null
    if (records.connecting(group, ask.from)?.ask != ask.id) return@mapNotNull null
    AskHere(ask.id, ask.group, ask.name, group.name, ask.at, group.isIncognito(ask.from), group.incognito, counts = !ask.seen)
}.sortedBy { it.at }

/** Whether there is still something to answer in [askId], one of [asksHere]. */
fun GroupRecords.canAnswer(askId: String): Boolean = asksHere(this).any { it.id == askId }

/** For whom a contact waits that came about by asking in a group, on either of the two phones: "Waiting for [name] ([group])". There is no link to be shown for it, and it goes by itself if they never meet. */
data class WaitsFor(val name: String, val group: String) { override fun toString() = "WaitsFor" }
val Contact.waitsFor: WaitsFor? get() = if (throughGroup && !met) WaitsFor(name, through) else null

// ---- one message ----
//
// Whose it is, is in the note: Note.mine, or else Note.from, the name they had when they said it, and Note.author.

/** So many of those it was for have a message: [have] of [of]. */
data class Having(val have: Int, val of: Int)

/**
 * On the host's phone: how many have [note], of those who are still in the group and whom it was for. Not its author, who has it anyway. Null if
 * it has yet to be given its place, on others' phones, or if nobody else was there. There [Note.delivered] says that the host's phone has it, and that is all anybody knows.
 */
fun GroupRecord.having(note: Note): Having? {
    if (!hosting || note.seq == 0L) return null
    val whom = present.filter {
        it.number != GroupBook.HOST && it.number != note.author && when {
            it.number in note.owed -> true
            // Some up to this place did not wait for them, and nobody knows any more which.
            note.seq <= it.missed -> false
            else -> it.wasInFor(note)
        }
    }
    return if (whom.isEmpty()) null else Having(whom.count { it.number !in note.owed }, whom.size)
}

/** Whoever comes in while somebody is speaking does not get that. */
private fun PersonRecord.wasInFor(note: Note) = since <= if (note.kind == Kind.VOICE) note.at else note.postedAt

/** On the host's phone: whether somebody [having] leaves out was to have [note] and may never have got it, having been away for too long. */
fun GroupRecord.mayLack(note: Note): Boolean =
    present.any { it.number != GroupBook.HOST && it.number != note.author && it.number !in note.owed && note.seq <= it.missed && it.wasInFor(note) }

/** On the host's phone: whether there was nobody [note] could go to. Whoever is out by now may have had it, and when they went is not known. */
fun GroupRecord.nobodyElse(note: Note): Boolean =
    people.none { it.number != GroupBook.HOST && it.number != note.author && it.state != PersonRecord.State.COMING && it.wasInFor(note) }

/** From where a message goes when it is burned. */
enum class Burning {
    /** From this phone and the other one, as with every contact. */
    BOTH,
    EVERYBODY,
    /** Only from this phone. The others keep it, and nobody is told. */
    HERE,
    /** Several were chosen, and it is [EVERYBODY] for some and [HERE] for the rest. */
    MIXED,
}

/** What burning [notes] would do, all of which are from this one group, or, for null, from one contact. */
fun GroupRecord?.burning(notes: Collection<Note>): Burning {
    if (this == null) return Burning.BOTH
    val all = notes.count { state == GroupRecord.State.IN && (hosting || it.mine) }
    return when (all) { 0 -> Burning.HERE; notes.size -> Burning.EVERYBODY; else -> Burning.MIXED }
}

/**
 * After how many of [notes], one group's as it is shown, the line "Some messages did not wait for you" goes: 0 for
 * above the first. Null if none were missed.
 */
fun GroupRecord.missedAfter(notes: List<Note>): Int? = if (missed == 0L) null else notes.indexOfLast { it.seq in 1..missed } + 1

/** What a copy of [note] in the vault is labelled with, which has to do without the group: who said it, and where. */
fun GroupRecord.label(note: Note): String =
    listOf(if (note.mine) "" else note.from, name).filter { it.isNotEmpty() }.joinToString(", ") { alone(it) }

/** So that a name in Hebrew or Arabic does not change places with the one beside it. */
private fun alone(name: String) =
    if (name.any { Character.getDirectionality(it).let { d -> d == Character.DIRECTIONALITY_RIGHT_TO_LEFT || d == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC } }) "\u2068$name\u2069" else name

// ---- the conversation ----

/**
 * What belongs in the conversation of a group, in its order. There it is all of it, also what was spoken by this phone's
 * owner, for with several people it is the only place where the order can be seen. Not one that is still being spoken.
 */
fun List<Note>.groupConversation(speaking: (String) -> Boolean): List<Note> = filter {
    when {
        it.burned -> false
        it.kind == Kind.VOICE -> it.playable && (it.total >= 0 || !it.mine && !speaking(it.id))
        // How far a file has got is worth seeing.
        else -> it.playable || it.file
    }
}

/** Whether each of [notes] can go at once. One of somebody else's that is not all here yet, and would go only from this phone, would come again. */
fun GroupRecord?.canGo(notes: Collection<Note>): Boolean =
    this == null || notes.all { it.whole || state == GroupRecord.State.IN && (hosting || it.mine) }

/**
 * The groups whose host has been away for [afterMs] and longer. After every start and every change of network a host is away
 * for some seconds, which is no news: see [Standing.HOST_AWAY]. [elapsedMs] never goes back.
 */
fun Flow<List<ContactState>>.hostsAway(afterMs: Long, elapsedMs: () -> Long): Flow<Set<String>> = channelFlow {
    val since = HashMap<String, Long>()
    map { all -> all.filter { it.group?.standing == Standing.HOST_AWAY }.mapTo(HashSet()) { it.contact.id } }.distinctUntilChanged().collectLatest { away ->
        since.keys.retainAll(away)
        away.forEach { since.putIfAbsent(it, elapsedMs()) }
        while (true) {
            val now = elapsedMs()
            val (long, new) = away.partition { now - since.getValue(it) >= afterMs }
            send(long.toSet())
            delay(new.minOfOrNull { since.getValue(it) + afterMs - now } ?: break)
        }
    }
}.distinctUntilChanged()
